package app.notebuddy.core.stt

import android.content.res.AssetManager
import android.util.Log
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.model.ModelCatalog
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * Transcribes a note by decoding it whole when it is at most [SINGLE_CHUNK_MAX_SECONDS] long, and otherwise by
 * tiling it into chunks of at most [maxChunkSeconds] and decoding each with Parakeet,
 * offsetting every word timestamp by the chunk's start so the merged result spans the whole note.
 *
 * Why chunking exists: a single Parakeet pass over a 5-minute file silently drops content (the same 30 s clip
 * concatenated ten times transcribed to 171 words instead of about 750). Each 30 s window decoded on its own is
 * complete, so the fix is to chunk first.
 *
 * How chunks are chosen: Silero VAD marks where speech is, and is used only to pick good cut points, never to
 * decide what to keep. Chunks tile the whole file contiguously, so no sample is skipped; each chunk ends no later
 * than the cap, snapped back to the onset of the next utterance when one is available, so a cut lands at a
 * speech onset rather than mid-word. Consecutive chunks share [OVERLAP_SECONDS] of audio so a word straddling a
 * cut is fully present in one of the two chunks; duplicates from the overlap are dropped by timestamp.
 *
 * The sherpa VAD is built with a null AssetManager. All models live as absolute paths in filesDir, and a non-null
 * AssetManager makes sherpa treat the model path as an asset name; it then fails to read the file and aborts the
 * process natively (sherpa-onnx issue #2562, seen on device as a silent death with no Java stack trace).
 */
class ChunkedTranscriber private constructor(
    private val recognize: (FloatArray, Int) -> SttResult,
    private val vadModelPath: String,
    private val maxChunkSeconds: Int,
    private val onClose: () -> Unit,
) : AutoCloseable {

    /** The Parakeet engine is owned and closed with this instance. */
    private constructor(engine: SttEngine, vadModelPath: String, maxChunkSeconds: Int) :
        this(engine::transcribe, vadModelPath, maxChunkSeconds, engine::close)

    /**
     * Same loop over a recognizer the caller supplies, so the window arithmetic and the resume path can be tested
     * without a model or a device. [vadModelPath] is only opened when the caller's state still needs the VAD pass;
     * a test that pre-fills `speechEnds` and sets `vadDone` never touches it. Nothing is closed by [close].
     */
    internal constructor(
        recognize: (FloatArray, Int) -> SttResult,
        vadModelPath: String,
        maxChunkSeconds: Int,
    ) : this(recognize, vadModelPath, maxChunkSeconds, {})

    /** Transcribes [samples] (16 kHz mono) and returns words with timestamps relative to the whole note. */
    fun transcribe(samples: FloatArray, sampleRate: Int = 16000): SttResult {
        val t0 = System.nanoTime()
        val cap = maxChunkSeconds * sampleRate
        val overlapSamples = (sampleRate * OVERLAP_SECONDS).toInt()
        val leadInSamples = (sampleRate * LEAD_IN_SECONDS).toInt()

        // A clip at most [SINGLE_CHUNK_MAX_SECONDS] long decodes in exactly one pass. This is measured, not a
        // guess: a 30 s clip decoded whole yields 75 words at WER 0.1125, while the same clip split at a 20 s cap
        // loses an interior span ("I thought you know, I heard a beep.") and yields only 69 words at WER 0.175.
        // The single-chunk threshold is therefore deliberately larger than the long-note window below.
        if (samples.size <= SINGLE_CHUNK_MAX_SECONDS * sampleRate) {
            // The retry ladder may ask for audio past the window end; clamp to the file so the extension just
            // decodes less, rather than throwing out of copyOfRange.
            val d = decodeWindow(0, samples.size, sampleRate) { s, e -> samples.copyOfRange(s, minOf(e, samples.size)) }
            val words = d.words
            lastChunkCount = 1
            lastChunkWords = listOf(words.size)
            lastChunkRetries = listOf(d.retries)
            lastRetryCount = d.retries
            lastChunkStartsSec = listOf(0f)
            lastDecodeMs = (System.nanoTime() - t0) / 1_000_000L
            return SttResult(words.joinToString(" ") { it.text }, words, lastDecodeMs)
        }

        // Speech ends come from the VAD pass; they are only used to choose cut points.
        val speechEnds = speechEnds(samples, sampleRate)

        // Decode with feedback. A precomputed tiling cannot know where Parakeet will stop: on a 20 s window it
        // sometimes decodes only ~13 s and drops the tail (measured `lastWordEnd` 12.8 s of a 20 s window), so a
        // fixed step leaves the dropped span covered by no chunk's output. Instead the next chunk starts at the
        // previous chunk's *decode stop* minus a lead-in, so the dropped tail is always re-decoded with context.
        val all = ArrayList<SttChunkWord>()
        val chunkStarts = ArrayList<Int>()
        val chunkRetries = ArrayList<Int>()
        var totalDecodeMs = 0L
        var offset = 0
        var index = 0
        while (offset < samples.size) {
            val hardEnd = minOf(offset + cap, samples.size)
            var end = hardEnd
            if (hardEnd < samples.size) {
                val searchFrom = maxOf(offset + 1, hardEnd - (sampleRate * SILENCE_SEARCH_SEC).toInt())
                end = speechEnds.lastOrNull { it in searchFrom until hardEnd } ?: hardEnd
            }
            val d = decodeWindow(offset, end, sampleRate) { s, e -> samples.copyOfRange(s, minOf(e, samples.size)) }
            totalDecodeMs += d.decodeMs
            for (w in d.words) {
                all += SttChunkWord(index, w.text, w.startSec, w.endSec)
            }
            chunkStarts += offset
            chunkRetries += d.retries
            val fromSec = d.from.toFloat() / sampleRate
            val durS = (end - offset).toFloat() / sampleRate
            Log.i(
                TAG,
                "chunk $index [${fromSec}..${fromSec + durS}s] words=${d.words.size} retries=${d.retries} " +
                    "lastWordEnd=${d.words.lastOrNull()?.endSec ?: 0f} " +
                    "head='${d.words.take(3).joinToString(" ") { it.text }}' " +
                    "tail='${d.words.takeLast(3).joinToString(" ") { it.text }}'",
            )

            if (end >= samples.size) break
            // Where the decoder actually stopped, in global samples. A chunk that decoded its whole window stops at
            // (or past) the window end; clamp to the window so we do not advance past it.
            val stopSec = d.words.lastOrNull()?.endSec ?: (end.toFloat() / sampleRate)
            val decodeStopGlobal = (stopSec * sampleRate).toInt()
            offset = nextOffset(offset, end, decodeStopGlobal, overlapSamples, leadInSamples)
            index++
        }

        val (words, perChunkWords) = joinWords(all, chunkStarts.size)
        val text = words.joinToString(" ") { it.text }
        lastChunkCount = chunkStarts.size
        lastChunkWords = perChunkWords.toList()
        lastChunkRetries = chunkRetries.toList()
        lastRetryCount = chunkRetries.sum()
        lastChunkStartsSec = chunkStarts.map { it.toFloat() / sampleRate }
        lastDecodeMs = (System.nanoTime() - t0) / 1_000_000L
        return SttResult(text, words, lastDecodeMs)
    }

    /** One decoded window: the sample range it actually covers, its words (absolute) and the retries used. */
    internal data class WindowDecode(val from: Int, val words: List<SttWord>, val retries: Int, val decodeMs: Long)

    /**
     * Decodes one window, retrying when the first attempt lost the window's head or returned no words at all.
     *
     * On the Note 10+ Parakeet occasionally emits EOS at frame 0 for an otherwise clear window, so the window
     * decodes to zero words and every word in it is lost. It is chaotic (the same window decodes fine on the Mac),
     * so the ladder perturbs the window instead of trying to predict the failure: (a) 0.25 s of the preceding
     * audio prepended, (b) 0.05 s trimmed off the start, (c) 0.25 s trimmed off the start. A window that decoded
     * to *zero* words on that first attempt also gets (d) [RETRY_SHIFT_SECONDS] and (e) [RETRY_SHIFT_BIG_SECONDS]
     * trimmed off the start, and (f)-(h) the window extended past its end by [RETRY_EXTEND_SECONDS]. All
     * candidates run and the candidate with the most words wins, so a failed retry can never make the result
     * worse than the empty first attempt. The end extension is the one that actually recovers the measured
     * failures: the decoder is stuck emitting EOS at frame 0 and the same audio decodes once the window is longer.
     *
     * The same chaos produces a *partial* decode: the window [35.8, 50.8) decoded to words only from 48.3 s on
     * (measured 2026-09-27 on conv_005_b), losing 12.5 s of speech that no other chunk's window covers. The first
     * attempt is then non-empty, so a ladder that fired only on emptiness would never run; [headDropped] widens
     * the trigger to that case, and the first attempt stays in the comparison so the retry can only add words.
     *
     * The ladder needs up to [RETRY_PAD_SECONDS] of audio *before* [from] and never needs the whole-file VAD pass,
     * so the streaming path uses the same rule. [read] returns the samples of the absolute range it is given; a
     * caller that cannot serve the pad returns an empty array, which drops that candidate only.
     *
     * Returned words carry absolute timestamps (relative to the file), including the shift of a padded candidate.
     */
    internal fun decodeWindow(
        from: Int,
        end: Int,
        sampleRate: Int,
        read: (Int, Int) -> FloatArray,
    ): WindowDecode {
        val total0 = System.nanoTime()
        val fromSec = from.toFloat() / sampleRate
        val firstWords = shiftWords(recognize(read(from, end), sampleRate).words, fromSec)
        // A decode is only usable when it covers its window's head. The first attempt stays in the comparison
        // below, so a retry that does no better than it changes nothing.
        if (!headDropped(firstWords, fromSec, end.toFloat() / sampleRate)) {
            return WindowDecode(from, firstWords, 0, (System.nanoTime() - total0) / 1_000_000L)
        }
        var bestFrom = from
        var best = firstWords
        var retries = 0
        for (candidate in retryCandidates(from, end, sampleRate, firstWords.isEmpty())) {
            val (candFrom, candEnd) = candidate
            if (candFrom == from && candEnd == end) continue
            val samples = read(candFrom, candEnd)
            if (samples.isEmpty()) continue
            retries++
            val shift = candFrom.toFloat() / sampleRate
            val r = recognize(samples, sampleRate)
            // The padded candidate hears [from - pad, end), so it also emits the words just before this window.
            // Keeping them would move this chunk's first word back before [from] and the join rule would then
            // delete that whole span from the previous chunk's output, which already decoded it. Only this
            // window's own audio counts, so the padded candidate is clamped to [fromSec]. An end-extended
            // candidate needs no clamp: its words that start past [end] belong to the next chunk's window, and
            // the join rule drops them there. Measured on conv_060_a, every word an extension recovers starts
            // inside the window, so the extension adds words rather than trading them.
            val words = if (candFrom < from) clampWindowStart(r.words, shift, fromSec) else shiftWords(r.words, shift)
            if (words.size > best.size) {
                best = words
                bestFrom = candFrom
            }
        }
        return WindowDecode(bestFrom, best, retries, (System.nanoTime() - total0) / 1_000_000L)
    }

    /** Runs the VAD pass and returns the speech-segment END sample indices, the only cut points we trust. */
    private fun speechEnds(samples: FloatArray, sampleRate: Int): List<Int> {
        val secs = samples.size.toDouble() / sampleRate
        val windowSize = VAD_WINDOW
        val vad = openVad(sampleRate, secs)
        // Feed VAD in windowSize-sample frames, exactly like sherpa-onnx-vad-with-offline-asr.cc. A single
        // acceptWaveform call with the whole array silently drops samples: the detector only processes whole
        // windows and never sees a full one, so it emits no segments.
        //
        // Every segment is kept, however short: a quiet "Hello? Hello?" at the head of a clip is real speech, and
        // dropping it is how content disappears. VAD is used only to choose where to cut, never to decide what to
        // keep. Segments are collected as [start, end) sample bounds of detected speech.
        val speech = ArrayList<IntArray>()
        try {
            var i = 0
            while (i < samples.size) {
                if (i + windowSize <= samples.size) {
                    vad.acceptWaveform(samples.copyOfRange(i, i + windowSize))
                } else {
                    vad.flush()
                }
                i += windowSize
                drain(vad, speech)
            }
            drain(vad, speech)
        } finally {
            runCatching { vad.release() }
        }
        return speech.map { it[1] }
    }

    /**
     * The one VAD configuration both the offline pass and the streaming pass use. The sherpa AssetManager must be
     * null: with a non-null AssetManager sherpa treats the absolute model path as an asset name, fails to read it,
     * and aborts the process natively (sherpa-onnx issue #2562). Passing null selects the newFromFile path, exactly
     * as SttEngine does for the recognizer.
     */
    private fun openVad(sampleRate: Int, secs: Double): Vad = Vad(null, VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(
            model = vadModelPath,
            threshold = 0.5f,
            minSilenceDuration = 0.5f,
            minSpeechDuration = 0.25f,
            windowSize = VAD_WINDOW,
            // Above the clip length: VAD must not force-cut a segment, we do the splitting ourselves.
            maxSpeechDuration = secs.toFloat(),
        ),
        sampleRate = sampleRate,
        numThreads = 1,
        provider = "cpu",
        debug = false,
    ))

    /**
     * Transcribes a file of any length through [reader], pulling one decode window at a time instead of holding the
     * whole file, and persisting [state] after every window so a killed run resumes where it stopped.
     *
     * Same windows, same arithmetic and same dedup as [transcribe] (both share [nextOffset] and [dedupWords]), so
     * the words are the same; the difference is that only one window's samples are ever in memory, which is what
     * makes an hour-long note possible. [onWindow] is called after each decode window with the state already
     * advanced; the caller writes the checkpoint and publishes progress there. The VAD pass that must run first
     * reads the file once without decoding anything, so it reports nothing: it cannot be resumed part-way and it
     * produces no window the caller could count.
     */
    fun transcribeStream(
        reader: WindowedWavReader,
        state: SttStreamState,
        onWindow: (SttStreamState) -> Unit = {},
    ): SttResult {
        val rate = reader.sampleRate
        val total = reader.numFrames
        val cap = maxChunkSeconds * rate
        val overlapSamples = (rate * OVERLAP_SECONDS).toInt()
        val leadInSamples = (rate * LEAD_IN_SECONDS).toInt()

        // Short clips keep the measured whole-file path: a 30 s clip decoded in one pass beats any tiling of it.
        if (total <= SINGLE_CHUNK_MAX_SECONDS.toLong() * rate) {
            val samples = FloatArray(total.toInt())
            reader.readRange(0, samples.size, samples)
            val r = transcribe(samples, rate)
            state.totalFrames = total
            state.sampleRate = rate
            state.vadDone = true
            state.done = true
            state.offset = total
            state.decodeMs = r.decodeMs
            return r
        }

        state.totalFrames = total
        state.sampleRate = rate

        // VAD cut points are needed before the first chunk can be placed, so this pass reads the whole file once
        // (bounded: one 512-sample window) and then is never repeated. A resume that died before it finished reruns
        // it from the start: VAD carries state between windows, so a mid-file restart would not be bit-identical.
        if (!state.vadDone) {
            val ends = ArrayList<IntArray>()
            val win = FloatArray(VAD_WINDOW)
            val vad = openVad(rate, total.toDouble() / rate)
            try {
                var i = 0L
                while (i < total) {
                    val n = reader.readRange(i, minOf(VAD_WINDOW.toLong(), total - i).toInt(), win)
                    if (n <= 0) break
                    if (n == VAD_WINDOW) vad.acceptWaveform(win) else vad.flush()
                    i += n
                    drain(vad, ends)
                }
                drain(vad, ends)
            } finally {
                runCatching { vad.release() }
            }
            state.speechEnds = ends.map { it[1] }.toIntArray()
            state.vadDone = true
        }

        val slice = FloatArray(cap)
        val chunkRetries = ArrayList<Int>()
        while (!state.done && state.offset < total) {
            val offset = state.offset.toInt()
            val hardEnd = minOf(offset.toLong() + cap, total).toInt()
            var end = hardEnd
            if (hardEnd.toLong() < total) {
                val searchFrom = maxOf(offset + 1, hardEnd - (rate * SILENCE_SEARCH_SEC).toInt())
                end = state.speechEnds.lastOrNull { it in searchFrom until hardEnd } ?: hardEnd
            }
            val n = reader.readRange(offset.toLong(), end - offset, slice)
            if (n <= 0) break
            // The window is already in [slice]; only the retry ladder's shifted ranges are read again. A shifted
            // range before [offset] (retry (a)'s pad) is served by the reader's random access.
            val readWindow: (Int, Int) -> FloatArray = { s, e ->
                if (s == offset && n == end - offset) {
                    if (n == slice.size) slice else slice.copyOf(n)
                } else {
                    val buf = FloatArray(e - s)
                    val got = reader.readRange(s.toLong(), buf.size, buf)
                    if (got == buf.size) buf else buf.copyOf(maxOf(got, 0))
                }
            }
            val d = decodeWindow(offset, end, rate, readWindow)
            state.decodeMs += d.decodeMs
            for (w in d.words) state.words += SttChunkWord(state.index, w.text, w.startSec, w.endSec)
            state.chunkStarts += offset
            chunkRetries += d.retries
            val fromSec = d.from.toFloat() / rate
            val durS = (end - offset).toFloat() / rate
            Log.i(
                TAG,
                "chunk ${state.index} [$fromSec..${fromSec + durS}s] words=${d.words.size} retries=${d.retries} " +
                    "lastWordEnd=${d.words.lastOrNull()?.endSec ?: 0f}",
            )
            if (end.toLong() >= total) {
                state.offset = total
                state.done = true
                onWindow(state)
                break
            }
            // Where the decoder actually stopped, in global frames. A chunk that decoded its whole window stops at
            // (or past) the window end; clamp to the window so we do not advance past it.
            val stopSec = d.words.lastOrNull()?.endSec ?: (end.toFloat() / rate)
            val decodeStopGlobal = (stopSec * rate).toInt()
            state.offset = nextOffset(offset, end, decodeStopGlobal, overlapSamples, leadInSamples).toLong()
            state.index++
            onWindow(state)
        }

        val result = buildResult(state)
        lastDecodeMs = state.decodeMs
        lastChunkRetries = chunkRetries.toList()
        lastRetryCount = chunkRetries.sum()
        return result
    }

    /**
     * The join rule over [SttStreamState.words], identical to the one at the end of [transcribe] (both call
     * [joinWords]): chunk i keeps only the words that start before the first word of chunk i+1, and a word the next
     * chunk re-decoded across the overlap is dropped when it repeats the previous kept word within
     * [JOIN_TOLERANCE_SEC].
     */
    private fun buildResult(state: SttStreamState): SttResult {
        val chunks = maxOf(state.chunkStarts.size, (state.words.maxOfOrNull { it.chunk } ?: -1) + 1)
        val (words, perChunkWords) = joinWords(state.words, chunks)
        lastChunkCount = state.chunkStarts.size
        lastChunkWords = perChunkWords.toList()
        lastChunkStartsSec = state.chunkStarts.map { it.toFloat() / state.sampleRate }
        return SttResult(words.joinToString(" ") { it.text }, words, state.decodeMs)
    }

    /** Chunks produced by the last [transcribe] call. */
    @Volatile
    var lastChunkCount: Int = 0
        private set

    /** Words kept per chunk in the last [transcribe] call, for diagnostics. */
    @Volatile
    var lastChunkWords: List<Int> = emptyList()
        private set

    /** Retries the empty-window ladder ran per chunk in the last [transcribe] call, for diagnostics. */
    @Volatile
    var lastChunkRetries: List<Int> = emptyList()
        private set

    /** Total empty-window retries in the last [transcribe] call. Zero on a clean run. */
    @Volatile
    var lastRetryCount: Int = 0
        private set

    /** Start seconds of each chunk in the last [transcribe] call, for diagnostics. */
    @Volatile
    var lastChunkStartsSec: List<Float> = emptyList()
        private set

    /** Wall time of the last [transcribe], including VAD and every chunk decode. */
    @Volatile
    var lastDecodeMs: Long = 0
        private set

    /** Pops every finished segment off the detector and records its [start, end) sample bounds. */
    private fun drain(vad: Vad, into: ArrayList<IntArray>) {
        while (!vad.empty()) {
            val seg = vad.front()
            into += intArrayOf(seg.start, seg.start + seg.samples.size)
            vad.pop()
        }
    }

    override fun close() = onClose()

    companion object {
        /** Silero VAD model file name in the models directory. */
        const val VAD_FILE = "silero_vad.onnx"
        /**
         * Cap for a single Parakeet decode window inside a LONG note.
         *
         * Measured on the Note 10+ (5-minute note, 10 copies of a 30 s clip): a 20 s window with the decode-feedback
         * loop below gives WER 0.1923, while a 30 s window gives WER 0.3282. Parakeet silently drops interior spans
         * from a long window, and a smaller window bounds how much one drop can cost. [SINGLE_CHUNK_MAX_SECONDS]
         * keeps clips short enough to decode whole out of this path entirely.
         */
        const val MAX_CHUNK_SECONDS = 15

        /**
         * A clip at most this long is decoded in a single pass, exactly as a short voice note always was.
         *
         * This is deliberately larger than [MAX_CHUNK_SECONDS]. Splitting a 30 s clip at a 20 s window loses an
         * interior phrase and drops the word count from 75 to 69 (WER 0.1125 -> 0.175); decoding it whole is both
         * faster and more accurate, so the single-chunk threshold is set at 30 s.
         */
        const val SINGLE_CHUNK_MAX_SECONDS = 30

        /**
         * Consecutive chunks share this much audio, so a word falling on a cut survives intact in one of them.
         * Sized above the residual tail risk of [MAX_CHUNK_SECONDS], not a token value: a boundary word plus its
         * lead-in context must fit, or the join dedup removes a word that only the previous chunk clipped.
         */
        const val OVERLAP_SECONDS = 2.5f

        /**
         * Context re-fed before the previous chunk's decode stop when the decoder stopped early. Parakeet needs a
         * little lead-in so the first word after the re-entry is not clipped by the join dedup.
         */
        const val LEAD_IN_SECONDS = 1.0f
        /** Two equal words from different chunks closer than this are the same utterance at a join. */
        const val JOIN_TOLERANCE_SEC = 0.5f
        /**
         * How far into a window its first word may start before the decode counts as having skipped the head.
         *
         * A window begins in speech or in at most [OVERLAP_SECONDS] of silence before speech, so its first word
         * normally lands within a second or two. Measured head-drops are far larger (12.5 s of a 15 s window on
         * conv_005_b), so this only has to separate "normal" from "clearly wrong".
         */
        const val HEAD_DROP_SECONDS = 5.0f

        /**
         * The head counts as skipped when the first word starts after this fraction of the window, whatever the
         * window's length. Keeps a whole-clip decode from firing on a clip that genuinely opens with silence.
         */
        const val HEAD_DROP_FRACTION = 0.5f
        /** Audio prepended before a window's start by retry (a) of the failed-window ladder. */
        const val RETRY_PAD_SECONDS = 0.25f
        /** Audio trimmed off a window's start by retry (b) of the failed-window ladder. */
        const val RETRY_TRIM_SMALL_SECONDS = 0.05f
        /** Audio trimmed off a window's start by retry (c) of the failed-window ladder. */
        const val RETRY_TRIM_BIG_SECONDS = 0.25f

        /**
         * Start shift of retry (d) of the failed-window ladder. Retries (a)-(c) perturb the start by at most
         * 0.25 s, which is not always enough: measured on conv_060_a, three windows returned zero words on the
         * first attempt *and* on all three of those candidates, losing about 2.2% of the reference words.
         */
        const val RETRY_SHIFT_SECONDS = 1.0f

        /**
         * Start shift of retry (e), the widest. A window that decoded nothing at all needs a perturbation large
         * enough to land outside whatever pathological state swallowed it, and the audio a wide trim removes is
         * not lost: the previous window's span already covered it, and the join rule attributes it to that chunk.
         */
        const val RETRY_SHIFT_BIG_SECONDS = 2.5f

        /**
         * End extensions of retries (f)-(h) of the failed-window ladder: the window is re-decoded with this much
         * more audio past its end.
         *
         * A start perturbation was measured to be the wrong lever. On conv_060_a three windows returned zero
         * words on the first attempt *and* on the 0.25 s pad, the 0.05 s trim, the 0.25 s trim, a 1.0 s shift and
         * a 2.5 s shift; on the device (conv_005_a) no start perturbation recovers any of the four empty windows
         * either. The state is the decoder emitting EOS at frame 0, and the same audio keeps decoding once the
         * window runs past it: +2 s recovers one of the three, +5 s another, +8 s all three. Extending the end
         * past the window is safe because every word it recovers starts *inside* the window (measured on both
         * files), and the extra audio past the end is the next chunk's, which the join rule keeps only once.
         */
        val RETRY_EXTEND_SECONDS = floatArrayOf(2f, 5f, 8f)

        /**
         * The sample ranges the retry ladder tries for a window that lost its head or decoded to nothing, in order.
         *
         * Pure, so the rule that recovers an empty window is unit-testable without a model. The perturbations are
         * additive, never a replacement: the first attempt stays in the caller's comparison, so a candidate can
         * only add words.
         *
         * The first three perturb the window's *start*, which was measured to be too weak on its own: on conv_060_a
         * three windows decoded to zero words on the first attempt and on the 0.25 s pad, the 0.05 s trim, the
         * 0.25 s trim, a 1.0 s shift *and* a 2.5 s shift. Extending the window's *end* is what recovers them,
         * because the pathological state is the decoder emitting EOS at frame 0 of the window, and the same audio
         * keeps decoding once the window runs past it. On the device (conv_005_a, baseline APK) the four empty
         * windows at 24.86 s, 108.48 s, 120.98 s and 265.99 s are the same failure, and no start perturbation
         * recovers any of them.
         *
         * An extended range may run past the file; the caller's read serves what exists and drops the candidate
         * when it returns nothing, so no clamp is needed here. The extended audio past the window belongs to the
         * next chunk, which re-decodes it, and the join rule keeps only this chunk's copy.
         */
        internal fun retryCandidates(
            from: Int,
            end: Int,
            sampleRate: Int,
            firstAttemptEmpty: Boolean,
        ): List<Pair<Int, Int>> {
            val padSamples = (sampleRate * RETRY_PAD_SECONDS).toInt()
            val trimSmall = (sampleRate * RETRY_TRIM_SMALL_SECONDS).toInt()
            val trimBig = (sampleRate * RETRY_TRIM_BIG_SECONDS).toInt()
            val candidates = ArrayList<Pair<Int, Int>>(8)
            // Retry (a) reads *before* [from], so it must stay first: decodeWindow clamps only that one.
            candidates += maxOf(0, from - padSamples) to end
            candidates += minOf(from + trimSmall, end) to end
            candidates += minOf(from + trimBig, end) to end
            if (firstAttemptEmpty) {
                // A window that decoded nothing has no words to lose, so it is worth trying a start shift big
                // enough to land outside whatever swallowed it. Trimming this much cannot drop speech the first
                // attempt would have kept: the ladder runs only when the head was skipped, and the previous
                // window's span already covered the trimmed audio.
                candidates += minOf(from + (sampleRate * RETRY_SHIFT_SECONDS).toInt(), end) to end
                candidates += minOf(from + (sampleRate * RETRY_SHIFT_BIG_SECONDS).toInt(), end) to end
                for (extra in RETRY_EXTEND_SECONDS) {
                    candidates += from to end + (sampleRate * extra).toInt()
                }
            }
            return candidates
        }
        /** How far back from the cap to look for a speech end (silence) to cut at. */
        const val SILENCE_SEARCH_SEC = 3.0f

        private const val TAG = "NoteBuddyChunk"

        /** VAD frame size in samples; the detector only processes whole windows. */
        private const val VAD_WINDOW = 512

        /**
         * Decides where the next chunk starts, given the current chunk's `[offset, end)` window and where the
         * decoder actually stopped ([decodeStopGlobal]).
         *
         * Pure arithmetic, so the rule that stops word loss is unit-testable without a model. Two cases:
         * - The decoder fell short of the window (a dropped tail): restart [LEAD_IN_SECONDS] before the stop, so the
         *   dropped audio is decoded again with fresh context. This is the fix for the measured 12.8 s-of-20 s stop.
         * - The decoder consumed the window: advance by the plain overlap step, no re-decode.
         * Never returns a value that does not advance, or the caller would loop.
         */
        internal fun nextOffset(
            offset: Int,
            end: Int,
            decodeStopGlobal: Int,
            overlapSamples: Int,
            leadInSamples: Int,
        ): Int {
            val nextFromStop = decodeStopGlobal - leadInSamples
            val nextFromStep = end - overlapSamples
            val next = minOf(nextFromStop, nextFromStep)
            return if (next > offset) next else maxOf(end, offset + 1)
        }

        /** True when the Parakeet files and the VAD model all exist. */
        fun ready(modelsDir: File): Boolean =
            SttEngine.ready(modelsDir) && File(modelsDir, VAD_FILE).isFile

    /**
     * True when a window's first decode cannot be trusted to cover its head.
     *
     * The Note 10+ emits EOS at frame 0 for a clear window now and then, so the window decodes to no words at
     * all. The same chaos also produces a *partial* decode that loses only the head: measured 2026-09-27 on
     * conv_005_b, the window [35.8, 50.8) returned words from 48.3 s on, and because the join rule cuts a chunk
     * at the next chunk's first word, the 12.5 s before 48.3 s appeared in no chunk's output. Both are caught by
     * one question: does the decode reach the window's start?
     *
     * A window starts either at a VAD speech end minus the overlap or at the previous decode stop minus the
     * lead-in, so it begins in speech or in at most [OVERLAP_SECONDS] of silence before speech; its first word
     * therefore normally lands within a second or two. A first word further in than [HEAD_DROP_FRACTION] of the
     * window (and at least [HEAD_DROP_SECONDS]) means the decoder skipped the head. The bounds are deliberately
     * loose, because the test only decides whether to *also* run the ladder: the first attempt stays in the
     * comparison, so a spurious trigger can add words but can never lose any, at the cost of extra decodes.
     */
    internal fun headDropped(words: List<SttWord>, fromSec: Float, endSec: Float): Boolean {
        if (words.isEmpty()) return true
        val gap = words.minOf { it.startSec } - fromSec
        // Both bounds matter. The fraction keeps a whole-clip decode (a voice note that opens with silence) from
        // firing on silence that is simply there, and the floor catches a real drop in a long window.
        return gap > maxOf(HEAD_DROP_SECONDS, (endSec - fromSec) * HEAD_DROP_FRACTION)
    }

        private fun norm(s: String): String = s.lowercase().trim().trim('.', ',', '?', '!')

        /**
         * The join rule over every chunk's words, in chunk order. Pure, so it is unit-testable without a model.
         *
         * A word that two chunks both decoded must be kept once, and the rule is per chunk rather than a global sort:
         * chunk i keeps only the words that start before the first word of chunk i+1. The next chunk re-decodes the
         * overlap with fresh context, so its copy of a boundary word is the trustworthy one, and a word the previous
         * chunk clipped is simply absent there. The equality check is kept as well, because the same word can survive
         * the cut when the next chunk's first word is a different one.
         *
         * Returns the merged words and how many of each chunk's words were kept.
         */
        internal fun joinWords(all: List<SttChunkWord>, chunkCount: Int): Pair<List<SttWord>, IntArray> {
            val words = ArrayList<SttWord>(all.size)
            val perChunkWords = IntArray(chunkCount)
            val firstWordStart = FloatArray(chunkCount) { Float.MAX_VALUE }
            for (w in all) {
                if (w.chunk < chunkCount && w.startSec < firstWordStart[w.chunk]) firstWordStart[w.chunk] = w.startSec
            }
            var prev: SttWord? = null
            var prevChunk = -1
            for (w in all) {
                if (w.chunk >= chunkCount) continue
                val cut = if (w.chunk + 1 < chunkCount) firstWordStart[w.chunk + 1] else Float.MAX_VALUE
                if (w.startSec >= cut) continue
                val duplicate = prev != null &&
                    w.chunk != prevChunk &&
                    w.startSec < prev.endSec + JOIN_TOLERANCE_SEC &&
                    norm(w.text) == norm(prev.text)
                if (duplicate) continue
                val kept = SttWord(w.text, w.startSec, w.endSec)
                words += kept
                perChunkWords[w.chunk]++
                prev = kept
                prevChunk = w.chunk
            }
            return words to perChunkWords
        }

        /**
         * Shifts a candidate's words into absolute time and drops the ones that belong to the audio before
         * [fromSec] that was only prepended as decode context.
         *
         * Pure, so the rule that keeps the padded retry from stealing the previous chunk's words is unit-testable.
         */
        internal fun clampWindowStart(words: List<SttWord>, shiftSec: Float, fromSec: Float): List<SttWord> =
            shiftWords(words, shiftSec).filter { it.startSec >= fromSec }

        /**
         * Moves a window-relative decode result into absolute (whole-file) time. Every path out of [decodeWindow]
         * goes through here: a window's recognizer output is always relative to the audio it was handed, and the
         * join rule compares those timestamps against a neighbouring chunk's, so an unshifted window would make
         * chunk i look as if it started at 0 s and drop nearly all of its words.
         */
        internal fun shiftWords(words: List<SttWord>, shiftSec: Float): List<SttWord> =
            words.map { SttWord(it.text, it.startSec + shiftSec, it.endSec + shiftSec) }

        /** Builds a chunking transcriber whose Parakeet engine is owned and closed with this instance. */
        fun create(assets: AssetManager, modelsDir: File): ChunkedTranscriber {
            val vad = File(modelsDir, VAD_FILE)
            require(vad.isFile) { "VAD model missing: ${vad.absolutePath}" }
            val recognizer = SttEngine.create(assets, modelsDir)
            return ChunkedTranscriber(recognizer, vad.absolutePath, MAX_CHUNK_SECONDS)
        }

        /** Pinned model id for the catalog entry (kept next to the code that needs it). */
        val MODEL: ModelCatalog.Group get() = ModelCatalog.VAD
    }
}

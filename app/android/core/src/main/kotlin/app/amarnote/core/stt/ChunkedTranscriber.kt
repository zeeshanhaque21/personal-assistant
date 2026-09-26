package app.amarnote.core.stt

import android.content.res.AssetManager
import android.util.Log
import app.amarnote.core.model.ModelCatalog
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
    private val recognizer: SttEngine,
    private val vadModelPath: String,
    private val maxChunkSeconds: Int,
) : AutoCloseable {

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
            val r = recognizer.transcribe(samples, sampleRate)
            val words = r.words
            lastChunkCount = 1
            lastChunkWords = listOf(words.size)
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
        val all = ArrayList<Pair<Int, SttWord>>()
        val chunkStarts = ArrayList<Int>()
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
            val slice = samples.copyOfRange(offset, end)
            val offsetSec = offset.toFloat() / sampleRate
            val r = recognizer.transcribe(slice, sampleRate)
            totalDecodeMs += r.decodeMs
            for (w in r.words) {
                all += index to SttWord(w.text, w.startSec + offsetSec, w.endSec + offsetSec)
            }
            chunkStarts += offset
            val durS = slice.size.toFloat() / sampleRate
            Log.i(
                TAG,
                "chunk $index [$offsetSec..${offsetSec + durS}s] words=${r.words.size} " +
                    "lastWordEnd=${r.words.lastOrNull()?.endSec ?: 0f} " +
                    "head='${r.words.take(3).joinToString(" ") { it.text }}' " +
                    "tail='${r.words.takeLast(3).joinToString(" ") { it.text }}'",
            )

            if (end >= samples.size) break
            // Where the decoder actually stopped, in global samples. A chunk that decoded its whole window stops at
            // (or past) the window end; clamp to the window so we do not advance past it.
            val decodeStopGlobal = (offset + ((r.words.lastOrNull()?.endSec ?: durS) * sampleRate)).toInt()
            offset = nextOffset(offset, end, decodeStopGlobal, overlapSamples, leadInSamples)
            index++
        }
        all.sortBy { it.second.startSec }

        // At a join the same word is decoded twice, once near the end of the previous chunk and once near the start
        // of the next (their overlap). Keep one. Comparing real words is more robust than a fixed time window: a
        // word that the previous chunk clipped is absent there, so the next chunk's copy must survive.
        val words = ArrayList<SttWord>()
        val perChunkWords = IntArray(chunkStarts.size)
        var lastChunk = -1
        for ((chunkIndex, w) in all) {
            val prev = words.lastOrNull()
            val duplicate = prev != null &&
                chunkIndex != lastChunk &&
                chunkIndex > 0 &&
                w.startSec < prev.endSec + JOIN_TOLERANCE_SEC &&
                normalize(w.text) == normalize(prev.text)
            if (!duplicate) {
                words += w
                perChunkWords[chunkIndex]++
                lastChunk = chunkIndex
            }
        }
        val text = words.joinToString(" ") { it.text }
        lastChunkCount = chunkStarts.size
        lastChunkWords = perChunkWords.toList()
        lastChunkStartsSec = chunkStarts.map { it.toFloat() / sampleRate }
        lastDecodeMs = (System.nanoTime() - t0) / 1_000_000L
        return SttResult(text, words, lastDecodeMs)
    }

    /** Runs the VAD pass and returns the speech-segment END sample indices, the only cut points we trust. */
    private fun speechEnds(samples: FloatArray, sampleRate: Int): List<Int> {
        val secs = samples.size.toDouble() / sampleRate
        // The sherpa AssetManager must be null: with a non-null AssetManager sherpa treats the absolute model path
        // as an asset name, fails to read it, and aborts the process natively (sherpa-onnx issue #2562). Passing
        // null selects the newFromFile path, exactly as SttEngine does for the recognizer.
        val windowSize = 512
        val vad = Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadModelPath,
                threshold = 0.5f,
                minSilenceDuration = 0.5f,
                minSpeechDuration = 0.25f,
                windowSize = windowSize,
                // Above the clip length: VAD must not force-cut a segment, we do the splitting ourselves.
                maxSpeechDuration = secs.toFloat(),
            ),
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        ))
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

    private fun normalize(s: String): String = s.lowercase().trim().trim('.', ',', '?', '!')

    /** Chunks produced by the last [transcribe] call. */
    @Volatile
    var lastChunkCount: Int = 0
        private set

    /** Words kept per chunk in the last [transcribe] call, for diagnostics. */
    @Volatile
    var lastChunkWords: List<Int> = emptyList()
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

    override fun close() = recognizer.close()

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
        /** How far back from the cap to look for a speech end (silence) to cut at. */
        const val SILENCE_SEARCH_SEC = 3.0f

        private const val TAG = "AmarChunk"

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

        /** Builds a chunking transcriber. [recognizer] is owned and closed with this instance. */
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

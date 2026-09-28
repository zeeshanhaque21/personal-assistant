package app.notebuddy.core.stt.google

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionPart
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.stt.SttChunkWord
import app.notebuddy.core.stt.SttResult
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttTranscriber
import app.notebuddy.core.stt.SttWord
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's own on-device recognizer (`android.speech.SpeechRecognizer`), fed a WAV file instead of the microphone.
 *
 * Available from API 33; the settings picker hides it below that and [app.notebuddy.core.stt.SttTranscribers] refuses
 * it, so the class is only ever constructed where it can run.
 *
 * The file is handed over as a `ParcelFileDescriptor` with [RecognizerIntent.EXTRA_AUDIO_SOURCE], in segmented
 * sessions with a pause-sized end-of-speech timer, one session resuming where the last one stopped (see
 * [recognize]). Word times come from [SpeechRecognizer.RECOGNITION_PARTS] where the platform provides them
 * (API 34+); on 33 the segment text is spread over the speech spans [Pcm] measured.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class GoogleOnDeviceTranscriber(private val context: Context) : SttTranscriber {

    override val label: String = "google-on-device"

    override suspend fun transcribeStream(
        reader: WindowedWavReader,
        state: SttStreamState,
        onWindow: (SttStreamState) -> Unit,
    ): SttResult {
        if (state.done) return sttResultOf(state)
        val t0 = System.nanoTime()
        state.totalFrames = reader.numFrames
        state.sampleRate = reader.sampleRate

        val wav: File = Pcm.sourceFile(context, requireNotNull(reader.file) { "no audio file" }, reader)
        // A seekable descriptor, not a paced pipe: a pipe reads as end-of-stream at the first gap between blocks,
        // which ended the segmented session after the first phrase (measured: 9 words from a 5-minute file).
        // The recognizer reads a real file at its own pace, which is what EXTRA_AUDIO_SOURCE documents.
        val raw = File(context.cacheDir, "stt-pcm-${wav.nameWithoutExtension}.pcm")
        Pcm.rawPcm(reader, raw)
        val recognized = withContext(Dispatchers.Main) { recognize(raw) }
        val decodeMs = (System.nanoTime() - t0) / 1_000_000

        val timed = recognized.words
            ?.let { WordTiming.fillEnds(it, reader.durationSec.toFloat()) }
            ?: WordTiming.distribute(
                recognized.text.split(Regex("\\s+")).filter { it.isNotBlank() },
                Pcm.energySpans(reader),
                reader.durationSec.toFloat(),
            )
        state.words.clear()
        for (w in timed) state.words += SttChunkWord(0, w.text, w.startSec, w.endSec)
        state.vadDone = true
        state.decodeMs += decodeMs
        state.done = true
        onWindow(state)
        return sttResultOf(state)
    }

    /**
     * Segmented sessions over the file, each one picking up where the last stopped.
     *
     * One session cannot cover a recording: handed a file, the platform recognizer decodes one phrase and then ends
     * the session at the first pause, however much audio is left (measured: 18 words from a 5-minute file, 3 s of
     * wall clock, the rest of the recording never heard). Stretching the silence timers over the whole window does
     * not help — it only makes each session sit on the pause for as long as the timer allows — so [intent] leaves
     * them at a normal talking-pause length and this loop does the work instead: every session is handed at most
     * [WINDOW_SEC] of audio, and the next one starts a fraction of a second after the last word the previous one
     * returned, so nothing between that word and the end of the window is skipped and the word itself is heard
     * again whole rather than cut in half (the repeat is dropped by [trimReheard]). A session that returns no words
     * at all was silence, and is stepped over by what it can have consumed, so a long pause cannot stall the loop.
     *
     * `createOnDeviceSpeechRecognizer` binds to the main looper, so the caller runs this on Main; the audio is read
     * by the recognizer process, not here. `pcm` is headerless PCM opened as a plain read-only descriptor: the
     * recognizer seeks and reads it itself, and a paced pipe made it stop at the first gap (measured, see
     * [transcribeStream]).
     */
    private suspend fun recognize(pcm: File): Recognized {
        val total = pcm.length()
        val text = StringBuilder()
        val words = ArrayList<SttWord>()
        val startedNs = System.nanoTime()
        // Three decodes' worth of audio plus a minute: far past any honest run, and it bounds a recognizer that
        // never reports anything at all.
        val budgetNs = total / PCM_BYTES_PER_SEC * 3_000_000_000L + 60_000_000_000L
        var start = 0L
        var session = 0
        try {
            while (start < total && session < MAX_SESSIONS && System.nanoTime() - startedNs < budgetNs) {
                session++
                val atSec = start / PCM_BYTES_PER_SEC.toFloat()
                val end = minOf(start + WINDOW_BYTES, total)
                val sessionStartNs = System.nanoTime()
                val one = try {
                    sessionWithRetry(pcm, start, end)
                } catch (t: Throwable) {
                    // A session that dies after earlier ones produced words is the end of the usable audio, not a
                    // failed transcription; with nothing yet, the caller sees the error.
                    if (words.isEmpty()) throw t
                    Log.w(TAG, "session $session failed at ${start / PCM_BYTES_PER_SEC}s, keeping ${words.size} words", t)
                    break
                }
                val fresh = trimReheard(one.words.orEmpty(), words)
                for (w in fresh) words += SttWord(w.text, w.startSec + atSec, w.endSec + atSec)
                if (one.text.isNotBlank()) text.append(one.text).append(' ')
                Log.i(
                    TAG,
                    "session $session start=${start / PCM_BYTES_PER_SEC}s window=${(end - start) / PCM_BYTES_PER_SEC}s " +
                        "words=${fresh.size}/${one.words?.size ?: 0} chars=${one.text.length} end=${one.reason} " +
                        "resume=${if (one.words.isNullOrEmpty()) "-" else "${one.words.last().startSec + atSec}s"}",
                )
                // The next session starts just before the last word this one heard, not at the end of its window:
                // the audio between that word and the window's end was a pause the session stopped in, so starting
                // there would only re-hear silence and drop whatever speech the pause hid. Starting a little before
                // the word makes sure a word the recognizer timed late is heard whole, not clipped; the overlap it
                // creates is dropped by [trimReheard].
                val heard = one.words?.lastOrNull()?.startSec
                val wallSec = (System.nanoTime() - sessionStartNs) / 1_000_000_000f
                start = maxOf(
                    when {
                        heard != null -> start + ((heard - RESUME_LEAD_SEC) * PCM_BYTES_PER_SEC).toLong()
                        // No words: the session heard silence, or decoded without reporting. Either way it can only
                        // have consumed what it ran for, so the wall clock is the honest bound on how far to step.
                        else -> start + minOf(
                            (end - start),
                            maxOf((wallSec * PCM_BYTES_PER_SEC).toLong(), (MIN_ADVANCE_SEC * PCM_BYTES_PER_SEC).toLong()),
                        )
                    },
                    start + (MIN_ADVANCE_SEC * PCM_BYTES_PER_SEC).toLong(),
                )
            }
            // With word timings the words are the transcript; the accumulated text is only for the older platform
            // path that reports no parts, where [transcribeStream] spreads it over the measured speech spans.
            return Recognized(
                words.joinToString(" ") { it.text }.ifEmpty { text.toString().trim() },
                words.ifEmpty { null },
            )
        } finally {
            runCatching { File(context.cacheDir, TAIL_PCM).delete() }
        }
    }

    /**
     * Drops the leading words of a session that repeat the tail of what is already collected. A session starts a
     * little before the last word the previous one returned, so its first words can be the same words again; the
     * overlap is short, so only a handful of words are ever compared.
     */
    private fun trimReheard(session: List<SttWord>, kept: List<SttWord>): List<SttWord> {
        val max = minOf(OVERLAP_WORDS, session.size, kept.size)
        for (n in max downTo 1) {
            val repeats = (0 until n).all { normalize(session[it].text) == normalize(kept[kept.size - n + it].text) }
            if (repeats) return session.drop(n)
        }
        return session
    }

    private fun normalize(word: String): String = word.lowercase().trim('.', ',', '?', '!', ';', ':')

    /**
     * [oneSession], retried when the recognizer is not ready for it yet. Destroying one recognizer tears the
     * on-device service down asynchronously, and a session started in that window fails on the spot with
     * `ERROR_SERVER_DISCONNECTED` from `checkRecognitionSupport` (measured: the second session of a run died
     * 30 ms after the first, keeping only the first phrase). The service is back a moment later.
     */
    private suspend fun sessionWithRetry(pcm: File, start: Long, end: Long): Session {
        var last: Throwable? = null
        for (attempt in 1..SESSION_ATTEMPTS) {
            try {
                return oneSession(slice(pcm, start, end))
            } catch (t: Throwable) {
                last = t
                if (attempt < SESSION_ATTEMPTS) {
                    Log.i(TAG, "session attempt $attempt failed (${t.message}), retrying")
                    delay(SESSION_RETRY_MS)
                }
            }
        }
        throw last ?: IllegalStateException("session failed")
    }

    /**
     * One segmented session over [slice]. `createOnDeviceSpeechRecognizer` binds to the main looper, so the caller
     * runs this on Main. Word times are relative to the start of [slice]; [recognize] shifts them.
     */
    private suspend fun oneSession(slice: File): Session {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        val executor = Executors.newSingleThreadExecutor()
        val text = StringBuilder()
        val parts = ArrayList<SttWord>()
        var reason = "timeout"
        try {
            ensureModel(recognizer, executor)
            // A session that never reports back is a bounded wait: the audio it was given, plus a margin for the
            // recognizer to flush what it has already decoded.
            withTimeoutOrNull(slice.length() / PCM_BYTES_PER_SEC * 1000L + 30_000L) {
                ParcelFileDescriptor.open(slice, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    suspendCancellableCoroutine { cont ->
                        var settled = false
                        fun settle(why: String, t: Throwable?) {
                            if (settled) return
                            settled = true
                            reason = why
                            if (t == null) cont.resume(Unit) else cont.resumeWithException(t)
                        }

                        recognizer.setRecognitionListener(object : RecognitionListener {
                            override fun onSegmentResults(bundle: Bundle) = absorb(bundle, text, parts)

                            override fun onEndOfSegmentedSession() = settle("end-of-session", null)

                            // A segmented session reports one segment at a time, but a session is only ever handed
                            // a phrase or two of audio, and the segment's words are final when they arrive here:
                            // settling on them ends the session at the phrase instead of leaving it to idle out on
                            // the silence timer. Absorbing it instead was what stalled a session on the pause for
                            // the whole stretched timer (measured).
                            override fun onResults(bundle: Bundle) {
                                absorb(bundle, text, parts)
                                settle("results", null)
                            }

                            override fun onError(error: Int) {
                                // Silence, at the start of a slice or in a pause inside it: ordinary news for a
                                // session, which [recognize] steps past. A segment with no speech in it reports
                                // the same way and the next segment still comes.
                                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                                    settle(errorName(error), null)
                                    return
                                }
                                settle(errorName(error), IllegalStateException("on-device recognition failed (${errorName(error)})"))
                            }

                            override fun onReadyForSpeech(params: Bundle?) {}
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() {}
                            override fun onPartialResults(partialResults: Bundle?) {}
                            override fun onEvent(eventType: Int, params: Bundle?) {}
                        })
                        cont.invokeOnCancellation { recognizer.cancel() }
                        recognizer.startListening(intent(pfd))
                    }
                }
            }
            return Session(text.toString().trim(), parts.ifEmpty { null }, reason)
        } finally {
            recognizer.destroy()
            executor.shutdown()
        }
    }

    /**
     * The bytes of [pcm] in `[start, end)`, as a file of their own. The recognizer reads its descriptor from
     * position zero, so a session cannot be handed the original file with a seek; a window that happens to cover
     * the whole file is passed through untouched, and anything else is copied.
     */
    private fun slice(pcm: File, start: Long, end: Long): File {
        if (start <= 0L && end >= pcm.length()) return pcm
        val out = File(context.cacheDir, TAIL_PCM)
        RandomAccessFile(pcm, "r").use { input ->
            input.seek(start)
            RandomAccessFile(out, "rw").use { sink ->
                sink.setLength(0)
                val buf = ByteArray(SLICE_BUFFER)
                var left = end - start
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    sink.write(buf, 0, n)
                    left -= n
                }
            }
        }
        return out
    }

    /** Collects the segment text and, from API 34, its word timings. */
    private fun absorb(bundle: Bundle, text: StringBuilder, parts: MutableList<SttWord>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val raw = bundle.getParcelableArrayList(SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart::class.java)
            if (!raw.isNullOrEmpty()) {
                for (p in raw) {
                    val w = (p.formattedText?.takeIf { it.isNotBlank() } ?: p.rawText.orEmpty()).trim()
                    // `</S>` and friends are stream markers, not words.
                    if (w.isEmpty() || (w.startsWith("<") && w.endsWith(">"))) continue
                    val at = p.timestampMillis / 1000f
                    // The progress and final callbacks can carry the same segment again; a word already taken at
                    // the same time is that same word, not a repeat in the audio.
                    if (parts.any { it.startSec == at && it.text == w }) continue
                    parts += SttWord(w, at, at)
                }
                return
            }
        }
        val alt = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        if (!alt.isNullOrBlank()) text.append(alt.trim()).append(' ')
    }

    /**
     * The recognizer's end-of-speech timers are left at a talking pause rather than stretched over the audio. On a
     * file they are what ends a session, and stretching them only makes the session sit on the pause for as long as
     * they allow: with them set to the length of the audio, a session decoded one phrase and then idled for the
     * whole timer (measured: 10 s of words from a 70 s session). A pause-sized timer ends the session where the
     * speech did, which is what [recognize] resumes from, so a session costs about as long as the audio it heard.
     */
    private fun intent(pfd: ParcelFileDescriptor? = null): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LOCALE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE_MS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, MIN_SPEECH_MS)
            if (pfd != null) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true)
            }
        }

    /**
     * The recognizer is useless until its language model is on the phone. `checkRecognitionSupport` says whether
     * English is installed, pending or merely supported; a supported-but-absent language is downloaded here and we
     * wait for it, because starting a session without it fails immediately with `ERROR_LANGUAGE_UNAVAILABLE`.
     */
    private suspend fun ensureModel(recognizer: SpeechRecognizer, executor: Executor) {
        // A dropped service connection fires neither callback (measured on the Pixel: "Connection to speech
        // recognition service lost" and then nothing), so the check is bounded and the failure left to sessionWithRetry.
        val support: RecognitionSupport = withTimeoutOrNull(SUPPORT_CHECK_MS) {
            suspendCancellableCoroutine { cont ->
                recognizer.checkRecognitionSupport(
                    intent(null),
                    executor,
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(recognitionSupport: RecognitionSupport) =
                            cont.resume(recognitionSupport)

                        override fun onError(error: Int) =
                            cont.resumeWithException(
                                IllegalStateException("cannot check on-device support (${errorName(error)})"),
                            )
                    },
                )
            }
        } ?: throw IllegalStateException("on-device support check did not answer in ${SUPPORT_CHECK_MS / 1000} s")
        val installed = support.installedOnDeviceLanguages
        if (installed.any { it.startsWith("en") }) return
        val known = support.pendingOnDeviceLanguages + support.supportedOnDeviceLanguages
        if (known.none { it.startsWith("en") }) {
            throw UnsupportedOperationException("the on-device recognizer does not support English on this phone")
        }
        val downloaded = withTimeoutOrNull(5 * 60_000) {
            suspendCancellableCoroutine { cont ->
                recognizer.triggerModelDownload(
                    intent(null),
                    executor,
                    object : ModelDownloadListener {
                        override fun onProgress(percent: Int) {}
                        override fun onSuccess() = cont.resume(Unit)
                        override fun onScheduled() = cont.resume(Unit)
                        override fun onError(error: Int) = cont.resumeWithException(
                            IllegalStateException("model download failed (${errorName(error)})"),
                        )
                    },
                )
            }
        }
        if (downloaded == null) throw IllegalStateException("timed out downloading the English recognition model")
    }

    private fun errorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
        else -> "error $code"
    }

    private companion object {
        const val TAG = "NoteBuddyGoogleStt"
        const val LOCALE = "en-US"
        const val SAMPLE_RATE = 16_000

        /** 16 kHz mono 16-bit: one second of audio is this many bytes, so a file's length is its duration. */
        const val PCM_BYTES_PER_SEC = SAMPLE_RATE * 2L

        /**
         * The end-of-speech timers handed to a session. A pause this long ends it, which is where [recognize]
         * resumes from; [MIN_SPEECH_MS] keeps a stray noise from being taken for a phrase.
         */
        const val PAUSE_MS = 1_200L
        const val MIN_SPEECH_MS = 600L

        /**
         * Audio handed to one session. The recognizer stops a session at roughly 45 s of decoded audio however much
         * it is given, so a window shorter than that is decoded whole; a longer one would be cut off mid-recording.
         */
        const val WINDOW_SEC = 40L
        const val WINDOW_BYTES = WINDOW_SEC * PCM_BYTES_PER_SEC

        /**
         * How far before the last word a session heard the next one starts: far enough that a word the recognizer
         * timed slightly late is heard whole rather than clipped, and the repeat is dropped by [trimReheard].
         */
        const val RESUME_LEAD_SEC = 0.35f

        /** Smallest step between sessions, so a session that hears nothing cannot pin the loop. */
        const val MIN_ADVANCE_SEC = 0.5f

        /** How many trailing words of a session may repeat the collected transcript. */
        const val OVERLAP_WORDS = 8

        /** Retries for a session that fails on the spot because the recognizer service is still coming up. */
        const val SESSION_ATTEMPTS = 4
        const val SESSION_RETRY_MS = 400L

        /** Bound on `checkRecognitionSupport`; a healthy service answers in well under a second. */
        const val SUPPORT_CHECK_MS = 10_000L

        /** Runaway guard: sessions advance at least [MIN_ADVANCE_SEC], so this bounds a pathological file. */
        const val MAX_SESSIONS = 400

        /** Scratch file for a resumed session's audio; deleted when the recording is done. */
        const val TAIL_PCM = "stt-pcm-tail.pcm"

        const val SLICE_BUFFER = 1 shl 16
    }
}

/**
 * What one segmented session produced, with the reason it stopped: the words and text are relative to the start of
 * the audio that session was handed, and [reason] is logged so a run says why each session ended.
 */
private class Session(val text: String, val words: List<SttWord>?, val reason: String)

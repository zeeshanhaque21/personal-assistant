package app.notebuddy.core.stt.google

import android.content.Context
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.stt.SttChunkWord
import app.notebuddy.core.stt.SttResult
import app.notebuddy.core.stt.SttStreamState
import app.notebuddy.core.stt.SttTranscriber
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import java.io.File
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeout

/**
 * ML Kit GenAI Speech Recognition, Basic mode (plan Q4), reading a WAV through a file descriptor.
 *
 * The engine returns whole segments of text with no word times, so [WordTiming] places the words over the speech
 * spans [Pcm] measures. One call per file: this is a file recognizer, not a streaming one, so it does not use the
 * chunk loop — [SttStreamState] still records the outcome, which is what makes a resumed run free.
 *
 * Backed by AICore, a system app on Pixel-class devices. Where it is missing the first `checkStatus` reports
 * UNAVAILABLE and the note fails with that message rather than silently transcribing nothing.
 */
class MlKitTranscriber(private val context: Context) : SttTranscriber {

    override val label: String = "mlkit-basic"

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
        // ML Kit takes raw headerless PCM arriving at microphone pace, not a WAV file, so the samples are
        // stripped into the cache and then fed through a pipe (see PacedPcmSource for why a file will not do).
        val raw = File(context.cacheDir, "stt-pcm-${wav.nameWithoutExtension}.pcm")
        Pcm.rawPcm(reader, raw)
        val recognizer = try {
            SpeechRecognition.getClient(
                speechRecognizerOptions {
                    preferredMode = SpeechRecognizerOptions.Mode.MODE_BASIC
                    locale = Locale.US
                },
            )
        } catch (t: Throwable) {
            // On a phone without AICore the bindings can fail before any call reaches the service, so the
            // missing-engine case is reported from here as well as from checkStatus below.
            throw IllegalStateException("ML Kit speech recognition is not available on this device (${t.javaClass.simpleName}: ${t.message})", t)
        }
        try {
            ensureReady(recognizer)

            val finalText = StringBuilder()
            var lastPartial = ""
            // Generous, but a recognizer that never completes would otherwise leave the note TRANSCRIBING
            // forever inside a foreground service.
            withTimeout((reader.durationSec * 8 + 120).seconds) {
                PacedPcmSource(raw, reader.sampleRate).use { paced ->
                    val request = speechRecognizerRequest {
                        audioSource = AudioSource.fromPfd(paced.source)
                    }
                    recognizer.startRecognition(request).collect { r ->
                        when (r) {
                            is SpeechRecognizerResponse.FinalTextResponse -> finalText.append(r.text).append(' ')
                            is SpeechRecognizerResponse.PartialTextResponse -> lastPartial = r.text
                            is SpeechRecognizerResponse.ErrorResponse ->
                                throw IllegalStateException("ML Kit speech failed: ${r.e.message}", r.e)

                            else -> {}
                        }
                    }
                }
            }

            val text = finalText.toString().trim().ifEmpty { lastPartial.trim() }
            return publish(reader, state, text, (System.nanoTime() - t0) / 1_000_000, onWindow)
        } finally {
            recognizer.close()
        }
    }

    /** Fails loudly when the engine cannot run here, and fetches the model when it is only downloadable. */
    private suspend fun ensureReady(recognizer: SpeechRecognizer) {
        var status = recognizer.checkStatus()
        if (status == FeatureStatus.UNAVAILABLE) {
            throw IllegalStateException("ML Kit speech recognition is not available on this device (AICore missing)")
        }
        if (status != FeatureStatus.AVAILABLE) {
            recognizer.download().collect { st ->
                if (st is DownloadStatus.DownloadFailed) {
                    throw IllegalStateException("ML Kit speech model download failed: ${st.e.message}", st.e)
                }
            }
            status = recognizer.checkStatus()
            if (status != FeatureStatus.AVAILABLE) {
                throw IllegalStateException("ML Kit speech model is still not available after download (status $status)")
            }
        }
    }

    /** Words with times, written into the checkpoint state so a resumed run returns them without touching a model. */
    private fun publish(
        reader: WindowedWavReader,
        state: SttStreamState,
        text: String,
        decodeMs: Long,
        onWindow: (SttStreamState) -> Unit,
    ): SttResult {
        val tokens = if (text.isBlank()) emptyList() else text.split(Regex("\\s+")).filter { it.isNotBlank() }
        val timed = WordTiming.distribute(tokens, Pcm.energySpans(reader), reader.durationSec.toFloat())

        state.words.clear()
        for (w in timed) state.words += SttChunkWord(0, w.text, w.startSec, w.endSec)
        state.vadDone = true
        state.decodeMs += decodeMs
        state.done = true
        onWindow(state)
        return sttResultOf(state)
    }
}

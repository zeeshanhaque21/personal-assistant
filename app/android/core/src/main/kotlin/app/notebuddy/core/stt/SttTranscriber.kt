package app.notebuddy.core.stt

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.stt.google.GoogleOnDeviceTranscriber
import app.notebuddy.core.stt.google.MlKitTranscriber
import app.notebuddy.domain.SttEngine
import java.io.File

/**
 * The STT seam (plan Q4/Q11): Parakeet stays the default, the two Google engines are optional.
 *
 * Everything a caller needs is [SttResult], so the rest of the pipeline does not know which engine ran. All three
 * share [SttStreamState] and the checkpoint, so switching engines mid-note is safe: a resumed run whose checkpoint
 * says `done` returns the stored words without touching a model.
 */
interface SttTranscriber : AutoCloseable {
    val label: String

    suspend fun transcribeStream(
        reader: WindowedWavReader,
        state: SttStreamState,
        onWindow: (SttStreamState) -> Unit = {},
    ): SttResult

    override fun close() {}
}

/**
 * [ChunkedTranscriber] keeps its own streaming loop — the only one that holds a bounded window for hours of audio —
 * so it is adapted rather than edited.
 */
internal class ParakeetTranscriber(private val inner: ChunkedTranscriber) : SttTranscriber {
    override val label: String = "parakeet"
    override suspend fun transcribeStream(
        reader: WindowedWavReader,
        state: SttStreamState,
        onWindow: (SttStreamState) -> Unit,
    ): SttResult = inner.transcribeStream(reader, state, onWindow)

    override fun close() = inner.close()
}

/** Picks the engine named in [SttEngine]. Throws (and the note goes FAILED with the message) when it cannot run. */
object SttTranscribers {
    fun create(context: Context, assets: AssetManager, modelsDir: File, engine: SttEngine): SttTranscriber =
        when (engine) {
            SttEngine.PARAKEET -> ParakeetTranscriber(ChunkedTranscriber.create(assets, modelsDir))

            SttEngine.GOOGLE_ON_DEVICE ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    GoogleOnDeviceTranscriber(context)
                } else {
                    // The settings picker hides it below 13; a note left on this engine still needs a real reason.
                    throw UnsupportedOperationException(
                        "Google on-device recognition needs Android 13 (API 33); this phone is API ${Build.VERSION.SDK_INT}",
                    )
                }

            SttEngine.MLKIT_BASIC -> MlKitTranscriber(context)
        }
}

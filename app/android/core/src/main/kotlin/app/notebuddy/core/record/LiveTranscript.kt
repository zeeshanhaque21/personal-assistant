/*
 * Live transcript preview while recording (Q31/Q37).
 *
 * Streaming Zipformer (sherpa-onnx OnlineRecognizer, int8, 20M params) fed the same PCM the recorder writes to
 * disk. It never touches the note: it only produces [partialText] for the record screen. When the model is not
 * installed the preview is simply empty and recording is unaffected.
 */
package app.notebuddy.core.record

import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** Wraps one streaming recognizer plus its decode stream. Feed [accept], read the running text back. */
internal class LiveTranscript(vararg dirs: File) : AutoCloseable {

    private val recognizer: OnlineRecognizer?
    private var stream: OnlineStream? = null
    private val committed = StringBuilder()

    init {
        val dir = dirs.firstOrNull { d -> FILES.all { File(d, it).isFile } }
        recognizer = dir?.let { runCatching { build(it) }.onFailure { e -> Log.w(TAG, "live preview unavailable", e) }.getOrNull() }
        stream = recognizer?.createStream()
    }

    /** True when the streaming model was loaded and the preview can produce text. */
    val available: Boolean get() = recognizer != null && stream != null

    /** Feeds [samples] (mono, 16 kHz); returns the running transcript (committed + current segment). */
    fun accept(samples: FloatArray): String {
        val r = recognizer ?: return ""
        val s = stream ?: return ""
        return runCatching {
            s.acceptWaveform(samples, SR)
            while (r.isReady(s)) r.decode(s)
            var current = r.getResult(s).text.trim()
            if (r.isEndpoint(s)) {
                if (current.isNotEmpty()) {
                    if (committed.isNotEmpty()) committed.append(' ')
                    committed.append(current)
                }
                r.reset(s)
                // The segment is now in [committed]; leaving [current] set would print it twice below.
                current = ""
            }
            if (committed.isEmpty()) current else if (current.isEmpty()) committed.toString() else "$committed $current"
        }.getOrDefault(committed.toString())
    }

    override fun close() {
        runCatching { stream?.release() }
        runCatching { recognizer?.release() }
        stream = null
    }

    private fun build(dir: File): OnlineRecognizer {
        fun p(name: String) = File(dir, name).absolutePath
        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = p("streaming-zipformer-encoder.int8.onnx"),
                decoder = p("streaming-zipformer-decoder.int8.onnx"),
                joiner = p("streaming-zipformer-joiner.int8.onnx"),
            ),
            tokens = p("streaming-zipformer-tokens.txt"),
            numThreads = 2,
            modelType = "zipformer",
        )
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SR, featureDim = 80),
            modelConfig = modelConfig,
            // Endpointing splits the running text into segments so the preview does not grow unbounded.
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, 1.2f, 0f),
                rule3 = EndpointRule(false, 0f, 20f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        return OnlineRecognizer(null, config)
    }

    companion object {
        private const val TAG = "NoteBuddyLive"
        const val SR = 16_000

        /** Every file the streaming model needs; the preview is unavailable unless all of them are present. */
        val FILES = listOf(
            "streaming-zipformer-encoder.int8.onnx",
            "streaming-zipformer-decoder.int8.onnx",
            "streaming-zipformer-joiner.int8.onnx",
            "streaming-zipformer-tokens.txt",
        )
    }
}

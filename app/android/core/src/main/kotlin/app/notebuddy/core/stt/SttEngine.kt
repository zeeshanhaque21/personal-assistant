package app.notebuddy.core.stt

import android.content.res.AssetManager
import app.notebuddy.core.model.ModelCatalog
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/** One recognized token with its start/end offsets in seconds, merged to whole words. */
data class SttWord(val text: String, val startSec: Float, val endSec: Float)
/** Raw output of one decode. */
data class SttResult(val text: String, val words: List<SttWord>, val decodeMs: Long)

/**
 * Parakeet TDT 0.6B v3 int8 through sherpa-onnx, CPU only (4 threads measured fastest on the Pixel).
 *
 * sherpa emits sub-word tokens: BPE pieces start with an overline U+2581 and the piece joins the previous
 * word with no space. We merge pieces into whole words, keep each word's start and take the end of its last
 * piece.
 */
class SttEngine private constructor(private val recognizer: OfflineRecognizer) : AutoCloseable {

    fun transcribe(samples: FloatArray, sampleRate: Int = 16000): SttResult {
        val t0 = System.nanoTime()
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            val r = recognizer.getResult(stream)
            val words = mergeTokens(r.tokens, r.timestamps)
            SttResult(r.text.trim(), words, (System.nanoTime() - t0) / 1_000_000L)
        } finally {
            stream.release()
        }
    }

    override fun close() {
        runCatching { recognizer.release() }
    }

    companion object {
        const val MODEL_ID = "parakeet-tdt-0.6b-v3-int8"
        private const val OVERLINE = '\u2581'
        private const val BLANK = "<blk>"
        private const val EOS = "</s>"
        private const val NUM_THREADS = 4

        /** True when all four parakeet files exist in [modelsDir]. */
        fun ready(modelsDir: File): Boolean =
            ModelCatalog.PARAKEET.files.all { File(modelsDir, it.name).isFile }

        /** Builds the recognizer. Throws when a file is missing so the caller can fall back. */
        /**
         * Builds the recognizer from absolute paths on disk.
         *
         * The sherpa AssetManager must be null here: with a non-null AssetManager sherpa treats every path as an
         * asset name and refuses to read files from storage (sherpa-onnx issue #2562). [assets] is kept in the
         * signature for callers that already hold it, but is intentionally not passed through.
         */
        @Suppress("UNUSED_PARAMETER")
        fun create(assets: AssetManager, modelsDir: File): SttEngine {
            val missing = ModelCatalog.PARAKEET.files.filter { !File(modelsDir, it.name).isFile }
            require(missing.isEmpty()) { "parakeet files missing: ${missing.map { it.name }}" }

            fun p(name: String) = File(modelsDir, name).absolutePath
            val modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = p("encoder.int8.onnx"),
                    decoder = p("decoder.int8.onnx"),
                    joiner = p("joiner.int8.onnx"),
                ),
                tokens = p("tokens.txt"),
                numThreads = NUM_THREADS,
                provider = "cpu",
                modelType = "nemo_transducer",
            )
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = modelConfig,
            )
            return SttEngine(OfflineRecognizer(null, config))
        }

        /**
         * Merges sherpa sub-word tokens into whole words, dropping the special `<blk>`/`</s>` pieces.
         *
         * Parakeet is a SentencePiece model whose word boundary is a *leading space* in the piece (" H", "ello",
         * " I"), not the `▁` (U+2581) sentinel: dumping the raw tokens showed pieces like [32,72]=" H" and
         * [101,108,108,111]="ello". We therefore split on a leading space and also accept a leading overline so
         * the same code handles either vocabulary convention. Each word keeps its first piece's start and its
         * last piece's end.
         */
        internal fun mergeTokens(tokens: Array<String>, timestamps: FloatArray): List<SttWord> {
            val out = ArrayList<SttWord>(tokens.size)
            var current: StringBuilder? = null
            var start = 0f
            var end = 0f
            fun flush() {
                val sb = current ?: return
                val s = sb.toString().trim()
                if (s.isNotEmpty()) out += SttWord(s, start, end)
                current = null
            }
            for (i in tokens.indices) {
                val raw = tokens[i]
                val t = timestamps.getOrElse(i) { if (timestamps.isNotEmpty()) timestamps.last() else 0f }
                if (raw == BLANK || raw == EOS) continue
                val startsWord = raw.startsWith(' ') || raw.startsWith(OVERLINE) || current == null
                val piece = raw.removePrefix(" ").removePrefix(OVERLINE.toString())
                if (startsWord) {
                    flush()
                    current = StringBuilder(piece)
                    start = t
                } else {
                    current!!.append(piece)
                }
                end = t
            }
            flush()
            return out
        }
    }
}

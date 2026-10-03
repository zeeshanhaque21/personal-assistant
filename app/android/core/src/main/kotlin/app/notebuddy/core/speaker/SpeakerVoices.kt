package app.notebuddy.core.speaker

import android.util.Log
import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.util.sha256Hex
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.Transcript
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File

/**
 * Turns a diarized transcript into per-local-speaker voice embeddings, without ever treating the diarizer's
 * local "Speaker N" numbers as cross-recording identities and without consulting the transcript LLM.
 *
 * Only isolated speech is used: a turn is rejected when another speaker overlaps it, when it is too short, or
 * when the samples are effectively silent. Samples are bounded, so a long note never buffers the whole file.
 * A model whose bytes do not match the pinned size/hash, an unusable sample, a non-finite/zero embedding, or
 * any extraction failure leaves the speaker [SpeakerIdentity.UNAVAILABLE] rather than guessing.
 */
internal class SpeakerVoices(
    private val extractorFactory: (File) -> Extractor = ::SherpaExtractor,
) {
    /** The native embedding seam; a fake implementation is used by unit tests. */
    interface Extractor : AutoCloseable {
        fun isReady(): Boolean
        /** Embedding for [samples] (16 kHz mono PCM in [-1, 1]); null when the model cannot produce one. */
        fun compute(samples: FloatArray): FloatArray?
    }

    fun extract(audio: File, model: File, transcript: Transcript, modelIsReady: Boolean = true): Transcript {
        val spec = ModelCatalog.SPEAKER_VOICE.files.single()
        if (!modelIsReady || !usableModel(model, spec.bytes, spec.sha256)) {
            return transcript.withUnavailable(newModel = null)
        }
        val extractor = runCatching { extractorFactory(model) }.getOrElse { t ->
            Log.w(TAG, "speaker extractor unavailable", t)
            return transcript.withUnavailable(newModel = null)
        }
        extractor.use {
            return runCatching {
                WindowedWavReader.open(audio).use { reader ->
                    val speakers = transcript.speakers.map { speaker -> identify(reader, speaker, transcript, extractor) }
                    transcript.copy(speakers = speakers)
                }
            }.getOrElse { t ->
                Log.w(TAG, "voice extraction failed for ${audio.name}", t)
                transcript.withUnavailable(newModel = null)
            }
        }
    }

    private fun identify(
        reader: WindowedWavReader,
        speaker: Speaker,
        transcript: Transcript,
        extractor: Extractor,
    ): Speaker {
        val turns = isolatedTurns(speaker.id, transcript)
        if (turns.isEmpty()) return speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)

        val samples = FloatArray(MAX_SAMPLES_MS * 16)
        var size = 0
        var firstStart = -1L
        var lastEnd = -1L
        for (turn in turns) {
            if (size >= MIN_SAMPLES_MS * 16) break
            val start = turn.startMs * 16
            val count = minOf((turn.endMs - turn.startMs) * 16, (samples.size - size).toLong()).toInt()
            if (count <= 0) continue
            val part = FloatArray(count)
            val read = reader.readRange(start, count, part)
            if (read <= 0) continue
            part.copyInto(samples, size, 0, read)
            size += read
            if (firstStart < 0) firstStart = turn.startMs
            lastEnd = turn.endMs
        }
        if (size < MIN_SAMPLES_MS * 16) return speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)
        if (rms(samples, size) < SILENCE_RMS) return speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)

        val embedding = extractor.compute(samples.copyOf(size))?.let(::normalize)
        if (embedding == null) return speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)
        return speaker.copy(
            voiceEmbedding = embedding,
            embeddingModel = ModelCatalog.SPEAKER_VOICE.id,
            excerptStartMs = firstStart,
            excerptEndMs = lastEnd,
        )
    }

    /** Turns by [speakerId] that no other speaker overlaps in time, longest first, bounded to [MAX_SAMPLES_MS]. */
    private fun isolatedTurns(speakerId: Int, transcript: Transcript): List<app.notebuddy.domain.SpeakerSegment> {
        val mine = transcript.segments.filter { it.speakerId == speakerId && it.endMs - it.startMs >= MIN_TURN_MS }
        return mine.filter { turn ->
            transcript.segments.none { other ->
                other.speakerId != speakerId && other.startMs < turn.endMs && other.endMs > turn.startMs
            }
        }.sortedByDescending { it.endMs - it.startMs }
    }

    private fun usableModel(model: File, bytes: Long, sha256: String): Boolean {
        if (!model.isFile || model.length() != bytes) return false
        return runCatching { sha256Hex(model).equals(sha256, ignoreCase = true) }.getOrDefault(false)
    }

    private fun rms(samples: FloatArray, size: Int): Float {
        var sum = 0.0
        for (i in 0 until size) sum += samples[i].toDouble() * samples[i]
        return kotlin.math.sqrt(sum / size).toFloat()
    }

    private fun Transcript.withUnavailable(newModel: String?): Transcript =
        copy(speakers = speakers.map {
            // A user-settled identity (confirmed remembered voice or explicit per-note label) is authoritative
            // and survives an unavailable voice model.
            if (it.identity == SpeakerIdentity.CONFIRMED || it.identity == SpeakerIdentity.LABELED) it
            else it.copy(identity = SpeakerIdentity.UNAVAILABLE)
        })

    private class SherpaExtractor(model: File) : Extractor {
        private val extractor = SpeakerEmbeddingExtractor(
            config = SpeakerEmbeddingExtractorConfig(
                model = model.absolutePath, numThreads = 2, debug = false, provider = "cpu",
            ),
        )
        override fun isReady(): Boolean = true
        override fun compute(samples: FloatArray): FloatArray? {
            val stream = extractor.createStream()
            try {
                stream.acceptWaveform(samples, SAMPLE_RATE)
                stream.inputFinished()
                if (!extractor.isReady(stream)) return null
                return extractor.compute(stream).takeIf { it.isNotEmpty() }
            } finally {
                stream.release()
            }
        }
        override fun close() = extractor.release()
    }

    companion object {
        private const val TAG = "SpeakerVoices"
        private const val SAMPLE_RATE = 16000
        /** Reject turns shorter than this: too little speech for a stable voiceprint. */
        internal const val MIN_TURN_MS = 1200L
        /** Need at least this much isolated speech before attempting an embedding. */
        internal const val MIN_SAMPLES_MS = 3000
        /** Cap compute and memory per speaker. */
        internal const val MAX_SAMPLES_MS = 20000
        /** Below this RMS the window is treated as silence and never enrolled. */
        internal const val SILENCE_RMS = 0.004f

        /** Returns an L2-normalized finite copy, or null when the vector is degenerate/not finite. */
        internal fun normalize(v: FloatArray): List<Float>? {
            var norm = 0.0
            for (x in v) {
                if (!x.isFinite()) return null
                norm += x.toDouble() * x
            }
            norm = kotlin.math.sqrt(norm)
            if (norm <= 0.0) return null
            return v.map { (it / norm).toFloat() }
        }
    }
}

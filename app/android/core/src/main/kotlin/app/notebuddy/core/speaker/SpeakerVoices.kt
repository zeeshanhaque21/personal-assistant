package app.notebuddy.core.speaker

import app.notebuddy.core.audio.WindowedWavReader
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.Transcript
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File

/** Voice identity is independent of diarizer-local speaker IDs and never inferred from LLM prose. */
internal object SpeakerVoices {
    fun extract(audio: File, model: File, transcript: Transcript): Transcript {
        if (!model.isFile || model.length() != ModelCatalog.SPEAKER_VOICE.files.single().bytes) {
            return transcript.copy(speakers = transcript.speakers.map { it.copy(identity = SpeakerIdentity.UNAVAILABLE) })
        }
        val extractor = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(
            model = model.absolutePath, numThreads = 2, debug = false, provider = "cpu",
        ))
        try {
            WindowedWavReader.open(audio).use { reader ->
                val speakers = transcript.speakers.map { speaker ->
                    // Discard overlapping turns and bound storage/compute to 20 seconds of isolated speech.
                    val turns = transcript.segments.filter { segment ->
                        segment.speakerId == speaker.id && segment.endMs - segment.startMs >= 1000 &&
                            transcript.segments.none { other ->
                                other.speakerId != speaker.id && other.startMs < segment.endMs && other.endMs > segment.startMs
                            }
                    }
                    val samples = FloatArray(20 * 16000)
                    var size = 0
                    for (turn in turns) {
                        if (size == samples.size) break
                        val start = turn.startMs * 16
                        val count = minOf((turn.endMs - turn.startMs) * 16, (samples.size - size).toLong()).toInt()
                        val part = FloatArray(count)
                        val read = reader.readRange(start, count, part)
                        part.copyInto(samples, size, 0, read)
                        size += read
                    }
                    if (size < 4 * 16000 || samples.take(size).all { kotlin.math.abs(it) < 0.001f }) {
                        speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)
                    } else {
                        val stream = extractor.createStream()
                        try {
                            stream.acceptWaveform(samples.copyOf(size), 16000)
                            stream.inputFinished()
                            if (!extractor.isReady(stream)) speaker.copy(identity = SpeakerIdentity.UNAVAILABLE)
                            else speaker.copy(voiceEmbedding = extractor.compute(stream).toList(),
                                embeddingModel = ModelCatalog.SPEAKER_VOICE.id)
                        } finally { stream.release() }
                    }
                }
                return transcript.copy(speakers = speakers)
            }
        } finally { extractor.release() }
    }
}

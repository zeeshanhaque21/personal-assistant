package app.notebuddy.core.queue

import app.notebuddy.core.stt.SttChunkWord
import app.notebuddy.core.stt.SttStreamState
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A long note is transcribed across process lifetimes: Device Health force-stops the app mid-run and the pipeline
 * resumes from checkpoint.json. The claim that a resumed run produces the same transcript as an uninterrupted one
 * rests entirely on this file carrying every field the decode loop reads — a dropped field resumes at a wrong offset
 * or silently loses decoded words, and nothing else in the build would notice.
 *
 * The other half is refusing to resume: a checkpoint left behind by a different audio file (a re-transferred note,
 * or a reprocess) must be ignored rather than replayed onto the new audio.
 */
class PipelineCheckpointTest {

    private val dir: File = Files.createTempDirectory("checkpoint").toFile()

    private fun state() = SttStreamState().apply {
        totalFrames = 4_690_000
        sampleRate = 16_000
        vadDone = true
        offset = 735_008
        index = 30
        decodeMs = 61_412
        done = false
        speechEnds = intArrayOf(0, 3_200, 91_000, 145_600)
        chunkStarts += listOf(0, 240_000, 480_000)
        words += SttChunkWord(0, "hello", 0.5f, 0.9f)
        words += SttChunkWord(2, "world", 30.25f, 30.75f)
    }

    @Test
    fun everyFieldTheDecodeLoopReadsSurvivesTheRoundTrip() {
        val file = PipelineCheckpoint.file(dir)
        PipelineCheckpoint(AUDIO_BYTES, AUDIO_MODIFIED, state()).save(file)

        val s = PipelineCheckpoint.read(file, AUDIO_BYTES, AUDIO_MODIFIED)!!.stt!!
        assertEquals(4_690_000L, s.totalFrames)
        assertEquals(16_000, s.sampleRate)
        assertTrue(s.vadDone)
        assertEquals(735_008L, s.offset)
        assertEquals(30, s.index)
        assertEquals(61_412L, s.decodeMs)
        assertTrue(!s.done)
        assertEquals(listOf(0, 3_200, 91_000, 145_600), s.speechEnds.toList())
        assertEquals(listOf(0, 240_000, 480_000), s.chunkStarts.toList())
        assertEquals(
            listOf(SttChunkWord(0, "hello", 0.5f, 0.9f), SttChunkWord(2, "world", 30.25f, 30.75f)),
            s.words.toList(),
        )
    }

    @Test
    fun aFinishedStateStaysFinishedSoTheLoopDoesNotRedecodeTheFile() {
        val file = PipelineCheckpoint.file(dir)
        PipelineCheckpoint(AUDIO_BYTES, AUDIO_MODIFIED, state().apply { done = true; offset = 4_690_000 }).save(file)

        val s = PipelineCheckpoint.read(file, AUDIO_BYTES, AUDIO_MODIFIED)!!.stt!!
        assertTrue(s.done)
        assertEquals(4_690_000L, s.offset)
    }

    @Test
    fun aCheckpointFromDifferentAudioIsIgnored() {
        val file = PipelineCheckpoint.file(dir)
        PipelineCheckpoint(AUDIO_BYTES, AUDIO_MODIFIED, state()).save(file)

        assertNull(PipelineCheckpoint.read(file, AUDIO_BYTES + 1, AUDIO_MODIFIED))
        assertNull(PipelineCheckpoint.read(file, AUDIO_BYTES, AUDIO_MODIFIED + 1))
    }

    @Test
    fun anOlderCheckpointFormatIsIgnoredInsteadOfGuessedAt() {
        val file = PipelineCheckpoint.file(dir)
        file.writeText(JSONObject().put("version", 0).put("audioBytes", AUDIO_BYTES).toString())

        assertNull(PipelineCheckpoint.read(file, AUDIO_BYTES, AUDIO_MODIFIED))
    }

    @Test
    fun noCheckpointOnDiskMeansStartFromZero() {
        assertNull(PipelineCheckpoint.read(PipelineCheckpoint.file(dir), AUDIO_BYTES, AUDIO_MODIFIED))
    }

    @Test
    fun savingReplacesThePreviousCheckpointAndLeavesNoTempFile() {
        val file = PipelineCheckpoint.file(dir)
        PipelineCheckpoint(AUDIO_BYTES, AUDIO_MODIFIED, state()).save(file)
        PipelineCheckpoint(AUDIO_BYTES, AUDIO_MODIFIED, state().apply { index = 41 }).save(file)

        assertEquals(41, PipelineCheckpoint.read(file, AUDIO_BYTES, AUDIO_MODIFIED)!!.stt!!.index)
        assertTrue(File(dir, "checkpoint.json.tmp").let { !it.exists() })
    }

    private companion object {
        const val AUDIO_BYTES = 147_001_760L
        const val AUDIO_MODIFIED = 1_758_970_000_000L
    }
}

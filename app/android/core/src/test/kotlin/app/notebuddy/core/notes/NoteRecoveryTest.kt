package app.notebuddy.core.notes

import app.notebuddy.core.record.WavWriter
import app.notebuddy.core.store.NoteStore
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A recording that is live when the process dies stays marked RECORDING on disk and nothing else ever clears
 * it, so without the recovery pass it would never reach the queue and the user would lose the note silently.
 * The WAV header is refreshed as data lands, so whatever bytes exist are playable: queue those, and fail only a
 * recording that captured nothing.
 */
class NoteRecoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun repo(notesDir: File) = NotesRepositoryImpl(
        store = NoteStore(notesDir),
        scope = CoroutineScope(Dispatchers.Unconfined),
        onDeleteOnDevice = {},
        onReprocess = {},
        onNoteChanged = {},
    )

    private fun writeRecording(notesDir: File, uid: String, audioBytes: Int): Note {
        val store = NoteStore(notesDir)
        val audio = store.audioFile(NoteOrigin.Phone, uid)
        audio.parentFile?.mkdirs()
        // A real header plus `audioBytes` of silence, exactly what a killed capture leaves behind.
        val wav = ByteArray(WavWriter.HEADER + audioBytes)
        "RIFF".toByteArray().copyInto(wav)
        audio.writeBytes(wav)
        val note = Note(
            uid = uid,
            origin = NoteOrigin.Phone,
            createdAt = Instant.ofEpochMilli(1_700_000_000_000),
            durationMs = 0L,
            title = null,
            tags = emptyList(),
            status = NoteStatus.RECORDING,
            audioPath = audio.absolutePath,
            transcript = null,
            error = null,
        )
        runBlocking { store.save(note) }
        return note
    }

    @Test
    fun anInterruptedRecordingWithAudioIsQueued() = runBlocking {
        val dir = tmp.newFolder("notes")
        writeRecording(dir, "rec-a", audioBytes = 32_000)

        repo(dir).load()

        val loaded = NoteStore(dir).loadAll().single()
        assertEquals(NoteStatus.QUEUED, loaded.status)
        assertEquals("rec-a", loaded.uid)
    }

    @Test
    fun anInterruptedRecordingWithNoAudioFails() = runBlocking {
        val dir = tmp.newFolder("notes")
        writeRecording(dir, "rec-b", audioBytes = 0)

        repo(dir).load()

        val loaded = NoteStore(dir).loadAll().single()
        assertEquals(NoteStatus.FAILED, loaded.status)
        assertNotNull(loaded.error)
    }

    @Test
    fun theRecoveryIsPersistedSoItDoesNotRepeat() = runBlocking {
        val dir = tmp.newFolder("notes")
        writeRecording(dir, "rec-c", audioBytes = 32_000)

        repo(dir).load()
        // A second start must see the already-fixed note, not re-derive it from the stale RECORDING status.
        val second = repo(dir)
        second.load()

        assertEquals(NoteStatus.QUEUED, second.notes.value.single().status)
        assertTrue(File(dir, "phone_rec-c/note.json").isFile)
    }
}

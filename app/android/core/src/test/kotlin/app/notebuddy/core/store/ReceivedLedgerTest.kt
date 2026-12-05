package app.notebuddy.core.store

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ledger decides what sync downloads. The measured failure it fixes: a second phone paired to the same device
 * saw only notes no phone had acked yet, so every note the first phone took was invisible to it.
 */
class ReceivedLedgerTest {

    private val root: File = Files.createTempDirectory("ledger").toFile()
    private val notes = File(root, "notes").apply { mkdirs() }
    private val ledger = ReceivedLedger(File(root, "received"), notes)
    private val mac = "02:00:00:00:00:01"

    @Test
    fun aNoteAnotherPhoneTookIsStillMissingHere() {
        assertFalse(ledger.has(mac, "1790441374-15"))
    }

    @Test
    fun aNoteAlreadyOnDiskCountsAsReceived() {
        File(notes, "02_00_00_00_00_01_1790441374-15").apply { mkdirs() }.resolve("note.json").writeText("{}")
        assertTrue(ledger.has(mac, "1790441374-15"))
        assertFalse(ledger.has("02:00:00:00:00:02", "1790441374-15"))
    }

    @Test
    fun aNoteDeletedInTheAppIsNotFetchedAgain() {
        ledger.add(mac, "1790441374-15")
        assertTrue(ledger.has(mac, "1790441374-15"))
        assertFalse(ledger.has(mac, "1790441374-16"))
    }
}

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
    private val mac = "ac:27:6e:d1:ee:c8"

    @Test
    fun aNoteAnotherPhoneTookIsStillMissingHere() {
        assertFalse(ledger.has(mac, "1790441374-15"))
    }

    @Test
    fun aNoteAlreadyOnDiskCountsAsReceived() {
        File(notes, "ac_27_6e_d1_ee_c8_1790441374-15").apply { mkdirs() }.resolve("note.json").writeText("{}")
        assertTrue(ledger.has(mac, "1790441374-15"))
        assertFalse(ledger.has("ac:27:6e:d1:ee:c9", "1790441374-15"))
    }

    @Test
    fun aNoteDeletedInTheAppIsNotFetchedAgain() {
        ledger.add(mac, "1790441374-15")
        assertTrue(ledger.has(mac, "1790441374-15"))
        assertFalse(ledger.has(mac, "1790441374-16"))
    }
}

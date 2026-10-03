package app.notebuddy.core.device

import app.notebuddy.core.store.DeviceStore
import app.notebuddy.domain.DeviceMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DeviceModeStoreTest {
    @get:Rule val folder = TemporaryFolder(File("build/two-mode-tests").apply { mkdirs() })

    @Test fun confirmedModeSurvivesIdentityRefreshButNotNewPairing() = runBlocking {
        val file = folder.newFile()
        val store = DeviceStore(file)
        store.save("aa", "address", "NoteBuddy", "1")
        store.saveConfirmedMode(DeviceMode.ALWAYS_ON.wireName)
        store.save("aa", "address", "NoteBuddy", "2")
        assertEquals("always_on", DeviceStore(file).load().mode)
        store.save("bb", "new-address", "Other", "2")
        assertNull(store.load().mode)
        store.clear()
        assertNull(store.load().mac)
    }

    @Test fun missingOrUnknownModeNeverBecomesAnOptimisticSelection() = runBlocking {
        val file = folder.newFile().apply { writeText("""{"mac":"aa","address":"address"}""") }
        assertNull(DeviceStore(file).load().mode)
        assertNull(DeviceMode.fromWire("unknown"))
        assertNull(DeviceMode.fromWire(""))
        assertEquals(DeviceMode.ALWAYS_ON, DeviceMode.fromWire("always_on"))
        assertEquals(DeviceMode.STANDBY, DeviceMode.fromWire("standby"))
    }
}

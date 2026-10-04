package app.notebuddy.share

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ShareAvailableSpaceTest {
    @Test fun firstShareUsesExistingCacheFilesystemBeforeExportRootExists() {
        val cache = Files.createTempDirectory("note-share-space").toFile()
        try {
            assertFalse(java.io.File(cache, "share-exports").exists())
            assertTrue(cache.usableSpace > 0)
            assertTrue(availableShareBytes(cache) > 0)
            assertFalse(java.io.File(cache, "share-exports").exists())
        } finally {
            cache.delete()
        }
    }
}

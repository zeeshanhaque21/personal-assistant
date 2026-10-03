package app.notebuddy.core.llm

import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.RandomAccessFile

/** Throwaway probe: applies [LlmModelFile.modelTypePatch] to a copy and re-reads the declared model type. */
class ModelTypePatchProbeTest {

    @Test
    fun probe() {
        val configured = System.getenv("NOTEBUDDY_LLM_PROBE_DIR")
        assumeTrue("Optional real-model probe: set NOTEBUDDY_LLM_PROBE_DIR inside the project", configured != null)
        val root = File(requireNotNull(configured))
        for (name in listOf("MiniCPM5-2B_int4.litertlm", "gemma-4-E2B-it.litertlm")) {
            val src = File(root, "models/$name")
            val copy = File.createTempFile("patched-", ".litertlm", root)
            src.copyTo(copy, overwrite = true)
            val before = declaredModelType(copy)
            val patch = LlmModelFile.modelTypePatch(copy)
            if (patch != null) {
                RandomAccessFile(copy, "rw").use { it.seek(patch.first); it.write(patch.second.toInt()) }
            }
            val after = declaredModelType(copy)
            val again = LlmModelFile.modelTypePatch(copy)
            println("PATCH $name declared=$before patch=$patch after=$after idempotent=${again == null}")
            copy.delete()
        }
    }

    /** The raw `LlmModelType` oneof tag byte, read back out of the file's own metadata section. */
    private fun declaredModelType(file: File): String {
        val header = RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(file.length().coerceAtMost(16 * 1024).toInt())
            raf.readFully(buf); buf
        }
        val root = 32 + u32(header, 32)
        val sectionMetadata = subTable(header, root, 1) ?: return "?"
        val objects = subTable(header, sectionMetadata, 0) ?: return "?"
        val count = u32(header, objects)
        for (i in 0 until count) {
            val element = objects + 4 + 4 * i
            val table = element + u32(header, element)
            val type = field(header, table, 3) ?: continue
            if (header[type].toInt() != 5) continue
            val begin = u64(header, field(header, table, 1)!!)
            val end = u64(header, field(header, table, 2)!!)
            val proto = RandomAccessFile(file, "r").use { raf ->
                raf.seek(begin); ByteArray((end - begin).toInt()).also { raf.readFully(it) }
            }
            var p = 0
            while (p < proto.size) {
                val tag = proto[p].toInt() and 0xFF; p++
                val fn = tag ushr 3; val wt = tag and 7
                if (wt == 0) { while (proto[p].toInt() and 0x80 != 0) p++; p++ }
                else if (wt == 2) {
                    var len = 0; var shift = 0
                    while (true) { val b = proto[p].toInt(); p++; len = len or ((b and 0x7F) shl shift); if (b and 0x80 == 0) break; shift += 7 }
                    if (fn == 6) {
                        val sub = proto.copyOfRange(p, p + len)
                        return "tag=0x%02x len=%d subfield=%d".format(sub[0], len, (sub[0].toInt() and 0xFF) ushr 3)
                    }
                    p += len
                } else if (wt == 5) p += 4 else if (wt == 1) p += 8 else return "?"
            }
        }
        return "?"
    }

    private fun u32(b: ByteArray, o: Int) = (0 until 4).fold(0) { a, i -> a or ((b[o + i].toInt() and 0xFF) shl (8 * i)) }
    private fun u64(b: ByteArray, o: Int) = (0 until 8).fold(0L) { a, i -> a or ((b[o + i].toLong() and 0xFF) shl (8 * i)) }
    private fun field(b: ByteArray, t: Int, i: Int): Int? {
        val vt = t - u32(b, t); val slot = 4 + i * 2
        if (slot + 2 > ((b[vt].toInt() and 0xFF) or ((b[vt + 1].toInt() and 0xFF) shl 8))) return null
        val off = (b[vt + slot].toInt() and 0xFF) or ((b[vt + slot + 1].toInt() and 0xFF) shl 8)
        return if (off == 0) null else t + off
    }
    private fun subTable(b: ByteArray, t: Int, i: Int): Int? = field(b, t, i)?.let { it + u32(b, it) }
}

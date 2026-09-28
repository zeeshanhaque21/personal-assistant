package app.notebuddy.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Tests for [LlmModelFile.validate], the guard that keeps a malformed `.litertlm` file from killing the app.
 *
 * The measured failure this locks down: pointing the engine at a file whose header is not a LiteRT-LM header
 * made the native loader throw with a message that is not valid modified UTF-8; JNI's `ThrowNew` then aborted
 * the whole process with SIGABRT, so no Kotlin `catch` could run. Every case here must therefore fail as a
 * plain [IllegalArgumentException] raised before any native call.
 */
class LlmModelFileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A preamble that passes every check, followed by filler standing in for the FlatBuffer. */
    private fun validModel(name: String = "model.litertlm", size: Long = 2L * 1024 * 1024): File {
        val f = tmp.newFile(name)
        val bytes = ByteArray(size.toInt())
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        putUint32(bytes, 8, 1) // major
        putUint32(bytes, 12, 6) // minor
        putUint32(bytes, 16, 0) // patch
        putUint64(bytes, 24, 4096) // header_end_offset
        f.writeBytes(bytes)
        return f
    }

    private fun putUint32(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) buf[offset + i] = ((value shr (8 * i)) and 0xFF).toByte()
    }

    private fun putUint64(buf: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) buf[offset + i] = ((value shr (8 * i)) and 0xFF).toByte()
    }

    @Test
    fun theRealMiniCPM5PreambleIsAccepted() {
        // Measured bytes from litert-community/MiniCPM5-2B MiniCPM5-2B_int4.litertlm: magic at 0, then
        // `01 00 00 00` (major 1), `06 00 00 00` (minor 6), then `90 02 00 00 00 00 00 00` (header_end 656).
        // Reading these little-endian gives version 1; a big-endian reader sees 16777216 and rejects a
        // perfectly good model, which is exactly what happened on device.
        val f = tmp.newFile("real-preamble.litertlm")
        val bytes = ByteArray(2 * 1024 * 1024)
        byteArrayOf(
            'L'.code.toByte(), 'I'.code.toByte(), 'T'.code.toByte(), 'E'.code.toByte(),
            'R'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(), 'M'.code.toByte(),
            0x01, 0x00, 0x00, 0x00,
            0x06, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0x90.toByte(), 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        ).copyInto(bytes, 0)
        f.writeBytes(bytes)
        assertEquals(f, LlmModelFile.validate(f))
    }

    @Test
    fun aWellFormedHeaderIsAccepted() {
        val f = validModel()
        assertEquals(f, LlmModelFile.validate(f))
    }

    @Test
    fun aMissingFileIsRejected() {
        val e = runCatching { LlmModelFile.validate(File(tmp.root, "absent.litertlm")) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
    }

    @Test
    fun randomBytesWithTheRightExtensionAreRejectedOnMagic() {
        val f = tmp.newFile("garbage.litertlm")
        val junk = ByteArray(2 * 1024 * 1024) { (it * 31).toByte() }
        f.writeBytes(junk)
        val e = runCatching { LlmModelFile.validate(f) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
        assertTrue("message must name the magic, was: ${e?.message}", e!!.message!!.contains("magic"))
    }

    @Test
    fun aTruncatedDownloadIsRejectedOnSize() {
        // The real failure mode: an interrupted `adb push`/download leaves a stub behind. The header cannot
        // be read at all, so the check must fire on the size before touching the file.
        val f = tmp.newFile("short.litertlm")
        f.writeBytes("LITERTLM".toByteArray(Charsets.US_ASCII))
        val e = runCatching { LlmModelFile.validate(f) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
        assertTrue("message must name the size, was: ${e?.message}", e!!.message!!.contains("smaller than"))
    }

    @Test
    fun aFileOfZerosWithALitertlmNameIsRejectedOnMagic() {
        // A pre-allocated-but-never-written file: right size, right extension, no magic.
        val f = tmp.newFile("zeros.litertlm")
        f.writeBytes(ByteArray(2 * 1024 * 1024))
        val e = runCatching { LlmModelFile.validate(f) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
        assertTrue("message must name the magic, was: ${e?.message}", e!!.message!!.contains("magic"))
    }

    @Test
    fun anUnsupportedMajorVersionIsRejected() {
        val f = validModel("v9.litertlm")
        val bytes = f.readBytes()
        putUint32(bytes, 8, 9)
        f.writeBytes(bytes)
        val e = runCatching { LlmModelFile.validate(f) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
        assertTrue("message must name the version, was: ${e?.message}", e!!.message!!.contains("major version 9"))
    }

    @Test
    fun anOversizedHeaderEndOffsetIsRejected() {
        val f = validModel("bigheader.litertlm", size = 4L * 1024 * 1024)
        val bytes = f.readBytes()
        putUint64(bytes, 24, 1L shl 40)
        f.writeBytes(bytes)
        val e = runCatching { LlmModelFile.validate(f) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $e", e is IllegalArgumentException)
        assertTrue("message must name the offset, was: ${e?.message}", e!!.message!!.contains("header end offset"))
    }
}

/**
 * Tests for [LlmModelFile.promptTemplate], the reader that repairs MiniCPM5-2B's chat template.
 *
 * The measured failure this locks down: MiniCPM5-2B_int4.litertlm's template contains
 * `tojson(ensure_ascii=False)`, and LiteRT-LM's minijinja renderer rejects the argument, so every tool
 * turn died with `Failed to apply template: too many arguments (in template:6)` and the model produced
 * zero tool calls.
 *
 * The template is a length-prefixed protobuf string in the `LlmMetadata` section that the header FlatBuffer
 * points at, so these tests build a real header of that shape. A NUL-delimited string in the FlatBuffer is
 * *not* the same thing: reading one back also picks up the length varint and tag that precede the template,
 * which is what the reader used to do (three stray bytes for MiniCPM5-2B, prepended to every prompt).
 */
class LlmPromptTemplateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * A `.litertlm` whose header is `HeaderPreamble` + a FlatBuffer listing one `LlmMetadataProto` section
     * at [SECTION_OFFSET], holding a protobuf whose field 7 is [template].
     *
     * The FlatBuffer is hand-built because the schema-generated builder is not on the unit-test classpath:
     * root table -> `section_metadata` (field 1) -> `objects` (field 0) vector of one `SectionObject`
     * (begin 1, end 2, data_type 3).
     */
    private fun modelWithTemplate(template: String, prefix: String = "tf_lite_prefill_decode"): File {
        val f = tmp.newFile("templated.litertlm")
        val bytes = ByteArray(2 * 1024 * 1024)
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        putUint32(bytes, 8, 1)
        putUint32(bytes, 12, 6)
        putUint64(bytes, 24, HEADER_END)
        // A decoy C string before the FlatBuffer: the reader must ignore it, since it is not the field.
        prefix.toByteArray(Charsets.UTF_8).copyInto(bytes, 512)

        val proto = protobufString(JINJA_FIELD, template)
        proto.copyInto(bytes, SECTION_OFFSET)
        writeHeaderFlatBuffer(bytes, SECTION_OFFSET, SECTION_OFFSET + proto.size)

        f.writeBytes(bytes)
        return f
    }

    /** `HeaderPreamble` + FlatBuffer, ending well inside the 16 KiB header bound the validator enforces. */
    private companion object {
        const val HEADER_END = 4096L
        const val SECTION_OFFSET = 16384
        const val JINJA_FIELD = 7

        fun putUint32(buf: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 4) buf[offset + i] = ((value shr (8 * i)) and 0xFF).toByte()
        }

        fun putUint64(buf: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 8) buf[offset + i] = ((value shr (8 * i)) and 0xFF).toByte()
        }

        fun putInt32(buf: ByteArray, offset: Int, value: Int) {
            putUint32(buf, offset, value.toLong() and 0xFFFFFFFFL)
        }

        fun putUint16(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }

        /** One protobuf `bytes` field: tag `(field << 3) | 2`, then a varint length, then the payload. */
        fun protobufString(field: Int, value: String): ByteArray {
            val payload = value.toByteArray(Charsets.UTF_8)
            val out = ArrayList<Byte>(payload.size + 8)
            var tag = (field shl 3) or 2
            while (tag >= 0x80) {
                out.add(((tag and 0x7F) or 0x80).toByte())
                tag = tag ushr 7
            }
            out.add(tag.toByte())
            var length = payload.size
            while (length >= 0x80) {
                out.add(((length and 0x7F) or 0x80).toByte())
                length = length ushr 7
            }
            out.add(length.toByte())
            payload.forEach { out.add(it) }
            return out.toByteArray()
        }

        /**
         * Lays out the FlatBuffer at offset 32 (from `LlmModelFile.FLATBUFFER_OFFSET`) whose section list has
         * the single entry `(data_type = 5, begin = [begin], end = [end])`.
         *
         * Sub-tables are reached through two hops, as the format requires: a vtable slot holds the offset to
         * a *uoffset* slot, and that uoffset points at the table. Regions, none overlapping:
         * root uoffset 32, root vtable 40, root table 48, `section_metadata` slot 56, section table 64,
         * section vtable 72, `objects` slot 80, vector 88, `SectionObject` vtable 96, its table 112.
         */
        fun writeHeaderFlatBuffer(buf: ByteArray, begin: Int, end: Int) {
            putUint32(buf, ROOT_PTR, (ROOT - ROOT_PTR).toLong()) // uoffset to the root table
            putInt32(buf, ROOT, ROOT - ROOT_VTABLE) // the table's back-pointer to its vtable
            putUint16(buf, ROOT_VTABLE, 8) // vtable size: 4 + 2 slots
            putUint16(buf, ROOT_VTABLE + 2, 8) // table size
            putUint16(buf, ROOT_VTABLE + 4, 0) // field 0 (system_metadata) absent
            putUint16(buf, ROOT_VTABLE + 6, SECTION_SLOT - ROOT) // field 1 (section_metadata)
            putUint32(buf, SECTION_SLOT, (SECTION_TABLE - SECTION_SLOT).toLong())

            putInt32(buf, SECTION_TABLE, SECTION_TABLE - SECTION_VTABLE)
            putUint16(buf, SECTION_VTABLE, 6) // vtable size: 4 + 1 slot
            putUint16(buf, SECTION_VTABLE + 2, 8) // table size
            putUint16(buf, SECTION_VTABLE + 4, OBJECTS_SLOT - SECTION_TABLE) // field 0 (objects)
            putUint32(buf, OBJECTS_SLOT, (VECTOR - OBJECTS_SLOT).toLong())

            putUint32(buf, VECTOR, 1L) // vector length
            putUint32(buf, VECTOR + 4, (OBJECT_TABLE - (VECTOR + 4)).toLong()) // element -> SectionObject

            putInt32(buf, OBJECT_TABLE, OBJECT_TABLE - OBJECT_VTABLE)
            putUint16(buf, OBJECT_VTABLE, 12) // vtable size: 4 + 4 slots
            putUint16(buf, OBJECT_VTABLE + 2, 25) // table size
            putUint16(buf, OBJECT_VTABLE + 4, 0) // items absent
            putUint16(buf, OBJECT_VTABLE + 6, 8) // begin_offset
            putUint16(buf, OBJECT_VTABLE + 8, 16) // end_offset
            putUint16(buf, OBJECT_VTABLE + 10, 24) // data_type
            putUint64(buf, OBJECT_TABLE + 8, begin.toLong())
            putUint64(buf, OBJECT_TABLE + 16, end.toLong())
            buf[OBJECT_TABLE + 24] = 5 // AnySectionDataType.LlmMetadataProto
        }

        const val ROOT_PTR = 32
        const val ROOT_VTABLE = 40
        const val ROOT = 48
        const val SECTION_SLOT = 56
        const val SECTION_TABLE = 64
        const val SECTION_VTABLE = 72
        const val OBJECTS_SLOT = 80
        const val VECTOR = 88
        const val OBJECT_VTABLE = 96
        const val OBJECT_TABLE = 112
    }

    @Test
    fun miniCPM5sEnsureAsciiArgumentIsRemoved() {
        // Exactly the construct MiniCPM5-2B ships, in both of its occurrences.
        val template =
            "{{- bos_token }}{%- if tools %}{%- for tool in tools %}{{- tool | tojson(ensure_ascii=False) }}" +
                "{%- endfor %}{%- endif %}" +
                "{%- for message in messages %}{{- message.content | tojson(ensure_ascii=False) }}{%- endfor %}"
        val fixed = LlmModelFile.normalizeTemplate(template)
        assertEquals(
            "{{- bos_token }}{%- if tools %}{%- for tool in tools %}{{- tool | tojson }}" +
                "{%- endfor %}{%- endif %}" +
                "{%- for message in messages %}{{- message.content | tojson }}{%- endfor %}",
            fixed,
        )
    }

    @Test
    fun aTemplateLiteRTLmAcceptsIsLeftAlone() {
        // Gemma 4 E2B's template has no `ensure_ascii`, so the runtime's own handling must stay in effect.
        assertTrue(LlmModelFile.normalizeTemplate("{%- for m in messages %}{{ m.content }}{%- endfor %}") == null)
    }

    @Test
    fun theTemplateIsReadOutOfTheModelHeader() {
        val template = "{{- bos_token }}{%- if tools %}{{- tool | tojson(ensure_ascii=False) }}{%- endif %}"
        val found = LlmModelFile.promptTemplate(modelWithTemplate(template))
        assertEquals(
            "{{- bos_token }}{%- if tools %}{{- tool | tojson }}{%- endif %}",
            found,
        )
    }

    @Test
    fun theTemplateIsNotPrefixedWithItsProtobufLength() {
        // The regression this locks down: the old NUL-delimited scan started three bytes early and handed
        // the runtime a template that began with `\x3a\x46\x07`, which the engine then prepended to prompts.
        // The template must come back exactly as written, first byte `{`.
        val template = "{{- bos_token }}{{ messages[0].content | tojson(ensure_ascii=False) }}"
        val found = LlmModelFile.promptTemplate(modelWithTemplate(template))
        assertEquals("{{- bos_token }}{{ messages[0].content | tojson }}", found)
    }

    @Test
    fun aModelWithoutATemplateYieldsNothing() {
        // No LlmMetadata section at all: the reader must not invent a template from the decoy string.
        val f = tmp.newFile("untemplated.litertlm")
        val bytes = ByteArray(2 * 1024 * 1024)
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        putUint32(bytes, 8, 1)
        putUint64(bytes, 24, HEADER_END)
        "tf_lite_prefill_decode".toByteArray(Charsets.UTF_8).copyInto(bytes, 512)
        "{{- decoy }}{{ not_a_template }}".toByteArray(Charsets.UTF_8).copyInto(bytes, 1024)
        f.writeBytes(bytes)
        assertEquals(null, LlmModelFile.promptTemplate(f))
    }

    @Test
    fun anAlreadyValidTemplateInAModelYieldsNothing() {
        val f = modelWithTemplate("{{- bos_token }}{%- for m in messages %}{{ m.content }}{%- endfor %}")
        assertEquals(null, LlmModelFile.promptTemplate(f))
    }
}

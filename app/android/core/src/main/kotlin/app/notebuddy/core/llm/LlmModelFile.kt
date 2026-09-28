package app.notebuddy.core.llm

import java.io.File
import java.io.RandomAccessFile

/**
 * Header validation for `.litertlm` model files, run *before* the native engine is created.
 *
 * LiteRT-LM's JNI layer reports a bad model by throwing a native exception whose message is not valid
 * modified UTF-8, and `ThrowNew` with such a message aborts the whole process (SIGABRT). There is no way
 * to catch that from Kotlin, so every check the native loader performs on the header is repeated here
 * where a failure is an ordinary [IllegalArgumentException].
 *
 * The format is `HeaderPreamble` followed by a FlatBuffer (see LiteRT-LM `runtime/util/litert_lm_streaming_loader.h`):
 *
 * ```
 * offset 0   char[8]  magic ("LITERTLM")
 * offset 8   uint32   major_version
 * offset 12  uint32   minor_version
 * offset 16  uint32   patch_version
 * offset 20  char[4]  padding
 * offset 24  uint64   header_end_offset (absolute position of the end of the FlatBuffer)
 * offset 32           FlatBuffer
 * ```
 */
object LlmModelFile {

    /** File-format magic; `IsLiteRTLMFile` in `schema/core/litertlm_read.cc` compares the first 8 bytes. */
    private val MAGIC = "LITERTLM".toByteArray(Charsets.US_ASCII)

    /** Size of `HeaderPreamble` in bytes. */
    private const val PREAMBLE_SIZE = 32L

    /** `kLitertLmHeaderMaxSize` in `runtime/util/litert_lm_loader.h`. */
    private const val HEADER_MAX_SIZE = 16L * 1024

    /** Major version the vendored runtime (0.17.1) writes and reads. */
    private const val SUPPORTED_MAJOR_VERSION = 1

    /**
     * Smallest plausible model: a real `.litertlm` is hundreds of megabytes, so anything below a megabyte is
     * a truncated download rather than a model. This floor is deliberately above [HEADER_MAX_SIZE], which is
     * what makes the loader's own "header runs past EOF" case unreachable once this check has passed.
     */
    private const val MIN_MODEL_BYTES = 1L * 1024 * 1024

    /** Throws [IllegalArgumentException] when [file] cannot be a LiteRT-LM model; returns it otherwise. */
    fun validate(file: File): File {
        require(file.isFile) { "model not found: ${file.absolutePath}" }
        val size = file.length()
        require(size >= MIN_MODEL_BYTES) {
            "model ${file.name} is ${size}B, smaller than the $MIN_MODEL_BYTES B minimum for a .litertlm file"
        }
        val preamble = readPreamble(file)
        val magic = preamble.copyOf(8).toString(Charsets.US_ASCII)
        require(magic == String(MAGIC, Charsets.US_ASCII)) {
            "model ${file.name} is not a .litertlm file: expected magic '${String(MAGIC)}', got '$magic'"
        }
        val major = readUint32(preamble, 8)
        require(major == SUPPORTED_MAJOR_VERSION.toLong()) {
            "model ${file.name} has .litertlm major version $major, this build reads $SUPPORTED_MAJOR_VERSION"
        }
        // The native loader allocates exactly this many bytes and reads them from offset 0, so a corrupt
        // value above the header bound makes it try to allocate and read far past the end of the file.
        val headerEnd = readUint64(preamble, 24)
        require(headerEnd in PREAMBLE_SIZE..HEADER_MAX_SIZE) {
            "model ${file.name} declares a header end offset of $headerEnd, outside $PREAMBLE_SIZE..$HEADER_MAX_SIZE"
        }
        return file
    }

    private fun readPreamble(file: File): ByteArray = RandomAccessFile(file, "r").use { raf ->
        val buf = ByteArray(PREAMBLE_SIZE.toInt())
        raf.readFully(buf)
        buf
    }

    // ---- prompt template -----------------------------------------------------------------------------

    /** Offset of the header FlatBuffer: it starts immediately after the 32-byte `HeaderPreamble`. */
    private const val FLATBUFFER_OFFSET = 32

    /**
     * Largest metadata section this reader will load. The two models measured here carry 9 346 B
     * (MiniCPM5-2B) and 12 192 B (Gemma 4 E2B); 1 MiB leaves room for a model with far more stop tokens
     * while keeping the allocation bounded by this code rather than by the file's own header.
     */
    private const val MAX_METADATA_BYTES = 1L * 1024 * 1024

    /** `AnySectionDataType.LlmMetadataProto` in `schema/core/litertlm_header_schema.fbs`. */
    private const val LLM_METADATA_PROTO = 5

    /** `LlmMetadata.jinja_prompt_template` in `runtime/proto/llm_metadata.proto`. */
    private const val JINJA_TEMPLATE_FIELD = 7

    /**
     * `tojson(ensure_ascii=False)` -> `tojson`.
     *
     * MiniCPM5-2B ships this spelling in two places. LiteRT-LM renders prompts with minijinja, whose
     * `tojson` builtin takes no arguments, so the stock template aborts the turn with
     * `Failed to apply template: too many arguments (in template:6)` and no tool call is ever produced.
     * Dropping the argument is semantics-preserving: it is the default (`ensure_ascii=True`), and minijinja
     * emits UTF-8 JSON either way.
     */
    private val TOJSON_ENSURE_ASCII = Regex("""tojson\(\s*ensure_ascii\s*=\s*(?:False|false|true|True)\s*\)""")

    /** Byte length of `tojson(ensure_ascii=False)`, used to size the extraction window. */
    private const val TOJSON_ENSURE_ASCII_LEN = 26

    /**
     * The model's own chat template, read straight out of the `.litertlm` header, or `null` when the file
     * carries none or the one it carries needs no repair.
     *
     * The template is a length-prefixed protobuf string inside the `LlmMetadata` section, not a C string,
     * so it is reached the way the runtime reaches it: `HeaderPreamble`, then the header FlatBuffer, whose
     * `section_metadata.objects` lists each section as `(data_type, begin_offset, end_offset)`; the section
     * typed [LLM_METADATA_PROTO] is the protobuf, whose field [JINJA_TEMPLATE_FIELD] is the template.
     *
     * Scanning for the Jinja delimiters instead would be shorter but wrong: the bytes immediately before the
     * template are the field's length varint and tag, so a NUL-delimited scan returns them as part of the
     * template (three bytes for MiniCPM5-2B) and that junk is then prepended to every prompt ahead of the
     * BOS token.
     */
    fun promptTemplate(file: File): String? {
        val template = rawPromptTemplate(file) ?: return null
        return normalizeTemplate(template)
    }

    /** The model's chat template exactly as the file stores it, before [normalizeTemplate]; `null` if none. */
    fun rawPromptTemplate(file: File): String? {
        val header = readWindow(file, HEADER_MAX_SIZE) ?: return null
        val section = metadataSection(header) ?: return null
        val proto = readRange(file, section.first, section.second - section.first) ?: return null
        return jinjaTemplate(proto)
    }

    /** `[begin, end)` of the `LlmMetadata` protobuf section in the header FlatBuffer, or `null` if absent. */
    private fun metadataSection(header: ByteArray): Pair<Long, Long>? = runCatching {
        val root = FLATBUFFER_OFFSET + readUint32(header, FLATBUFFER_OFFSET).toInt()
        // LiteRTLMMetaData: 0 = system_metadata, 1 = section_metadata.
        val sectionMetadata = subTable(header, root, 1) ?: return null
        // SectionMetadata: 0 = objects.
        val objects = subTable(header, sectionMetadata, 0) ?: return null
        val count = readUint32(header, objects).toInt()
        for (i in 0 until count) {
            // Each vector element is itself a uoffset to a SectionObject table.
            val element = objects + 4 + 4 * i
            val table = element + readUint32(header, element).toInt()
            // SectionObject: 0 = items, 1 = begin_offset, 2 = end_offset, 3 = data_type.
            val type = field(header, table, 3) ?: continue
            if (header[type].toInt() != LLM_METADATA_PROTO) continue
            val begin = field(header, table, 1) ?: continue
            val end = field(header, table, 2) ?: continue
            return readUint64(header, begin) to readUint64(header, end)
        }
        null
    }.getOrNull()

    /** Address of the FlatBuffer table in field [index] of [table], following that field's uoffset. */
    private fun subTable(buf: ByteArray, table: Int, index: Int): Int? {
        val slot = field(buf, table, index) ?: return null
        return slot + readUint32(buf, slot).toInt()
    }

    // ---- model type ----------------------------------------------------------------------------------

    /** `LlmMetadata.llm_model_type` in `runtime/proto/llm_metadata.proto`. */
    private const val MODEL_TYPE_FIELD = 6

    /** `LlmModelType.minicpm5` in `runtime/proto/llm_model_type.proto`; field 12 of the oneof. */
    private const val MINICPM5_MODEL_TYPE = 12

    /** `LlmModelType.generic_model`, the oneof's field 1 - what MiniCPM5-2B's file actually declares. */
    private const val GENERIC_MODEL_TYPE = 1

    /** Model file names whose `generic_model` declaration must be read as `minicpm5`; see [modelTypePatch]. */
    private val MINICPM5_MODELS = Regex("""minicpm""", RegexOption.IGNORE_CASE)

    /**
     * `(fileOffset, replacementByte)` that turns [file]'s `LlmModelType` into `minicpm5`, or `null` when the
     * file needs no correction.
     *
     * MiniCPM5-2B's `LlmMetadata` declares `generic_model` even though its weights and its bundled chat
     * template are MiniCPM5's. LiteRT-LM 0.17.1 selects the code that *parses tool calls* from this field, and
     * `GenericDataProcessor` has no tool handling at all (`CreateDataProcessorConfigFromLlmModelType` ->
     * `CreateGenericDataProcessorConfig`), so a `run_intent` call would come back as raw text with
     * `toolCalls` empty. `MiniCpm5DataProcessor` exists and its defaults (`code_fence_start = "<function name="`,
     * `code_fence_end = "</function>"`) are exactly the `<function name="...">`/`<param name="...">` XML the
     * template instructs the model to emit, so the declaration is what is wrong, not the parser.
     *
     * `LlmModelType` is a protobuf oneof, so its serialised form is a tag followed by that field's encoding.
     * Both `generic_model` and `minicpm5` are empty messages, so each is the two bytes `tag, 0x00` and the
     * substitution is the single byte `0x0A -> 0x62`. The file's own length never changes, which is what makes
     * this safe to do in place rather than by rewriting a 1.5 GB file.
     *
     * The same patch could equally be applied to a repaired copy on disk; doing it in memory keeps the
     * sideloaded weights byte-identical to what was downloaded, so the model under test is the published one.
     */
    fun modelTypePatch(file: File): Pair<Long, Byte>? {
        if (!MINICPM5_MODELS.containsMatchIn(file.name)) return null
        val header = readWindow(file, HEADER_MAX_SIZE) ?: return null
        val section = metadataSection(header) ?: return null
        val proto = readRange(file, section.first, section.second - section.first) ?: return null
        val (start, length) = lengthDelimitedField(proto, MODEL_TYPE_FIELD) ?: return null
        // Empty oneof field: `tag, 0x00`. Anything else is a model type this patch does not understand.
        if (length != 2 || proto[start + 1].toInt() != 0) return null
        val declared = proto[start].toInt() and 0xFF
        if (declared != (GENERIC_MODEL_TYPE shl 3) or 2) return null
        return (section.first + start) to ((MINICPM5_MODEL_TYPE shl 3) or 2).toByte()
    }

    /** Absolute address of FlatBuffer table field [index], or `null` when the field is absent. */
    private fun field(buf: ByteArray, table: Int, index: Int): Int? {
        val vtable = table - readInt32(buf, table)
        val slot = 4 + index * 2
        if (slot + 2 > readUint16(buf, vtable)) return null
        val offset = readUint16(buf, vtable + slot)
        return if (offset == 0) null else table + offset
    }

    /** Field [JINJA_TEMPLATE_FIELD] of a serialised `LlmMetadata` protobuf, or `null` when it has none. */
    private fun jinjaTemplate(proto: ByteArray): String? {
        val (start, length) = lengthDelimitedField(proto, JINJA_TEMPLATE_FIELD) ?: return null
        return String(proto, start, length, Charsets.UTF_8)
    }

    /**
     * `(payloadOffset, payloadLength)` of length-delimited field [number] in [proto], or `null` when the
     * protobuf ends first. Only the wire types `LlmMetadata` actually uses are walked; anything else means
     * this is not the message the caller expects, so the walk stops rather than guessing.
     */
    private fun lengthDelimitedField(proto: ByteArray, number: Int): Pair<Int, Int>? {
        var p = 0
        while (p < proto.size) {
            val (tag, afterTag) = varint(proto, p) ?: return null
            val wireType = (tag and 7L).toInt()
            p = when (wireType) {
                0 -> varint(proto, afterTag)?.second ?: return null
                1 -> afterTag + 8
                5 -> afterTag + 4
                2 -> {
                    val (length, start) = varint(proto, afterTag) ?: return null
                    val end = start + length.toInt()
                    if (length < 0 || end > proto.size) return null
                    if (tag ushr 3 == number.toLong()) return start to length.toInt()
                    end
                }
                else -> return null
            }
        }
        return null
    }

    /** `(value, nextOffset)` of the varint at [offset], or `null` when it runs past the end. */
    private fun varint(buf: ByteArray, offset: Int): Pair<Long, Int>? {
        var value = 0L
        var shift = 0
        var p = offset
        while (p < buf.size) {
            val b = buf[p].toInt()
            value = value or ((b and 0x7F).toLong() shl shift)
            p++
            if (b and 0x80 == 0) return value to p
            shift += 7
            if (shift > 63) return null
        }
        return null
    }

    /**
     * [template] with the constructs LiteRT-LM's minijinja renderer rejects replaced by equivalents it
     * accepts, or `null` when nothing needed changing. `null` is the common case (Gemma 4 E2B) and lets the
     * caller leave the runtime's own template handling alone.
     */
    internal fun normalizeTemplate(template: String): String? {
        val fixed = TOJSON_ENSURE_ASCII.replace(template) { "tojson" }
        return if (fixed == template) null else fixed
    }

    private fun readWindow(file: File, limit: Long): ByteArray? {
        val size = minOf(file.length(), limit).toInt()
        if (size <= 0) return null
        return RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(size)
            raf.readFully(buf)
            buf
        }
    }

    /** [length] bytes at absolute [offset], or `null` when the range is empty, huge, or unreadable. */
    private fun readRange(file: File, offset: Long, length: Long): ByteArray? {
        if (offset < 0 || length <= 0 || length > MAX_METADATA_BYTES) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(length.toInt())
                raf.readFully(buf)
                buf
            }
        }.getOrNull()
    }

    // The header is a packed C struct read by `memcpy` on little-endian ARM, so its integers are
    // little-endian. Measured against MiniCPM5-2B_int4.litertlm: bytes 8..11 are `01 00 00 00`, i.e.
    // major version 1 only when read little-endian (big-endian gives 16777216).
    private fun readUint32(buf: ByteArray, offset: Int): Long =
        (0 until 4).fold(0L) { acc, i -> acc or ((buf[offset + i].toLong() and 0xFF) shl (8 * i)) }

    private fun readUint64(buf: ByteArray, offset: Int): Long =
        (0 until 8).fold(0L) { acc, i -> acc or ((buf[offset + i].toLong() and 0xFF) shl (8 * i)) }

    /** Signed: a FlatBuffer table's first word is the distance *back* to its vtable. */
    private fun readInt32(buf: ByteArray, offset: Int): Int = readUint32(buf, offset).toInt()

    private fun readUint16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)
}

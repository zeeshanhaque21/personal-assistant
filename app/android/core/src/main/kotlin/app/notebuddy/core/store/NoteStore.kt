package app.notebuddy.core.store

import app.notebuddy.core.util.optStringOrNull
import app.notebuddy.core.util.optIntOrNull
import app.notebuddy.core.util.optLongOrNull
import app.notebuddy.core.util.optDoubleOrNull
import app.notebuddy.core.util.strictIntOrNull
import app.notebuddy.core.util.strictBoolOrNull
import app.notebuddy.core.util.readText
import app.notebuddy.core.util.toJsonArray
import app.notebuddy.core.util.toStringList
import app.notebuddy.core.util.writeTextAtomic
import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionTier
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteOrigin
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.RecordingContext
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.SuggestedAction
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * On-disk representation of one note.
 *
 * Layout: filesDir/notes/<originKey>_<uid>/  where originKey is the device MAC or "phone"
 *   note.json      - this object (atomic write via temp + rename)
 *   audio.wav      - the verified transfer or in-app recording
 *   transcript.json - the transcript only, duplicated for tooling convenience
 *
 * No Room / KSP: a plain directory per note keeps the AGP 9 built-in-Kotlin toolchain risk at zero.
 */
internal object NoteCodec {

    /**
     * Schema version of the persisted/wire recording-context object. 1 is the current version; a legacy object
     * with no `contextVersion` is treated as version 0. The codec decodes anything in `0..CONTEXT_VERSION` and
     * rejects anything newer, unknown or non-integer.
     */
    internal const val CONTEXT_VERSION = RecordingContext.CURRENT_VERSION

    /** Directory-name prefix for a note: the device MAC for device notes, "phone" for phone recordings. */
    fun originKey(origin: NoteOrigin): String = when (origin) {
        is NoteOrigin.Device -> origin.mac
        NoteOrigin.Phone -> "phone"
    }

    fun json(note: Note): JSONObject = JSONObject().apply {
        put("uid", note.uid)
        put("origin", originJson(note.origin))
        put("createdAt", note.createdAt.toEpochMilli())
        put("durationMs", note.durationMs)
        put("title", note.title ?: JSONObject.NULL)
        put("titleIsUserEdited", note.titleIsUserEdited)
        put("titleProvisional", note.titleProvisional)
        put("summaryStale", note.summaryStale)
        put("actionsStale", note.actionsStale)
        put("reviewDirty", note.reviewDirty)
        put("enrichmentError", note.enrichmentError ?: JSONObject.NULL)
        put("tags", note.tags.toJsonArray())
        put("tagsManuallyAdded", note.tagsManuallyAdded.toJsonArray())
        put("status", note.status.name)
        put("audioPath", note.audioPath ?: JSONObject.NULL)
        put("transcript", note.transcript?.let(::transcriptJson) ?: JSONObject.NULL)
        put("error", note.error ?: JSONObject.NULL)
        put("summary", note.summary ?: JSONObject.NULL)
        put("suggestions", JSONArray().apply { for (s in note.suggestions) put(suggestionJson(s)) })
        put("recordingContext", note.recordingContext?.let(::recordingContextJson) ?: JSONObject.NULL)
    }

    /**
     * Only present fields are written, so a null field stays absent rather than becoming a zero. Reading a
     * legacy note (no object) yields null, distinct from an object with all-null fields.
     */
    /**
     * The full context object stored on the note and sent over Wi-Fi; also the input to post-persist geocoding.
     *
     * Preserve the received schema version across storage and transport; legacy context is never restamped.
     */
    internal fun recordingContextJson(ctx: RecordingContext): JSONObject = JSONObject().apply {
        put("contextVersion", ctx.contextVersion)
        put("clearLocation", ctx.clearLocation)
        put("startedAtUtcMs", ctx.startedAtUtcMs ?: JSONObject.NULL)
        put("contextSyncedAtUtcMs", ctx.contextSyncedAtUtcMs ?: JSONObject.NULL)
        put("timezoneId", ctx.timezoneId ?: JSONObject.NULL)
        put("timezoneOffsetMinutes", ctx.timezoneOffsetMinutes ?: JSONObject.NULL)
        put("latitude", ctx.latitude ?: JSONObject.NULL)
        put("longitude", ctx.longitude ?: JSONObject.NULL)
        put("locationFixUtcMs", ctx.locationFixUtcMs ?: JSONObject.NULL)
        put("accuracyMeters", ctx.accuracyMeters ?: JSONObject.NULL)
        put("approximate", ctx.approximate)
        put("timeSynchronized", ctx.timeSynchronized)
        put("nearbyAddress", ctx.nearbyAddress ?: JSONObject.NULL)
        put("geocodingProvider", ctx.geocodingProvider ?: JSONObject.NULL)
        put("geocodedAtUtcMs", ctx.geocodedAtUtcMs ?: JSONObject.NULL)
    }

    /**
     * Reads a persisted note's stored recording context; returns null when the note has none (legacy or
     * context-less).
     *
     * This is the ONE decode path that honours the persisted `contextVersion`. A missing version is a legacy
     * object (written before the field existed): accepted as version 0, so legacy notes still load. A present
     * but non-integer, negative, or newer-than-[CONTEXT_VERSION] value is NOT silently reinterpreted as
     * current: the context is rejected (reads as absent) so a future/forged persisted schema is never decoded
     * with today's field meanings.
     *
     * The bare wire-mapping [recordingContextObject] deliberately does NOT apply this policy: it maps the
     * device payload the sender already validated, so callers that hold a trusted object keep the non-null
     * contract.
     */
    internal fun recordingContextFrom(j: JSONObject): RecordingContext? {
        val o = j.optJSONObject("recordingContext") ?: return null
        if (!acceptedContextVersion(o)) return null
        return recordingContextObject(o)
    }

    /**
     * Validates a context object's `contextVersion` before it is trusted.
     *
     * A missing version is a legacy object (written before the field existed): accepted as version 0, so legacy
     * notes still load. A present but non-integer, negative, or newer-than-[CONTEXT_VERSION] value is not
     * silently reinterpreted as current: it is rejected (the field reads as absent) so a future/forged schema is
     * never decoded with today's field meanings.
     */
    internal fun acceptedContextVersion(o: JSONObject): Boolean {
        if (!o.has("contextVersion")) return true // legacy, interpreted as version 0
        val v = o.strictIntOrNull("contextVersion")
        return v != null && v in 0..CONTEXT_VERSION
    }

    /**
     * The bounded context object for a single BLE ATT write. The device negotiates MTU 247, so one write carries
     * at most 244 payload bytes; the full context (with a long IANA timezone id and full coordinate precision) is
     * ~276 bytes and would be silently dropped. This compact form is the SAME field names the device already
     * validates, with coordinates trimmed to 4 dp (~11 m, matching the geocode cache grid) and the timezone
     * offset kept but the id dropped. Nothing is fabricated: an omitted field is simply absent for the device.
     *
     * Because trimming moves the point, the wire never advertises a finer accuracy than the 4 dp rounding: the
     * sent accuracy is raised to at least the rounding error (so a "3 m" fix cannot arrive as "3 m" at an ~11 m
     * grid), and the context is flagged approximate. This is what prevents the device from claiming the phone's
     * submeter accuracy at coordinates the rounding already moved.
     *
     * Returns null when the context has no usable clock or location, so the caller sends nothing rather than an
     * empty update. The wire byte length is asserted <= [BLE_CONTEXT_MAX_BYTES] by RecordingContextWireTest.
     */
    internal fun compactWire(ctx: RecordingContext): JSONObject? {
        if (ctx.contextSyncedAtUtcMs == null && !ctx.hasLocation && !ctx.clearLocation) return null
        return JSONObject().apply {
            // Versioned so the firmware can reject a schema it does not understand instead of guessing.
            put("contextVersion", ctx.contextVersion)
            if (ctx.clearLocation) put("clearLocation", true)
            put("timeSynchronized", ctx.timeSynchronized)
            // Absence of a fix is not revocation; only the provider's explicit intent clears retained location.
            ctx.contextSyncedAtUtcMs?.let { put("contextSyncedAtUtcMs", it) }
            ctx.timezoneOffsetMinutes?.let { put("timezoneOffsetMinutes", it) }
            if (ctx.hasLocation && !ctx.clearLocation) {
                val lat = round4(ctx.latitude!!)
                val lon = round4(ctx.longitude!!)
                // Great-circle displacement introduced by trimming, so accuracy reflects the wire, not the phone.
                val quantized = quantizeErrorMeters(ctx.latitude!!, ctx.longitude!!, lat, lon)
                put("latitude", lat)
                put("longitude", lon)
                put("approximate", ctx.approximate || quantized > 0.0)
                ctx.locationFixUtcMs?.let { put("locationFixUtcMs", it) }
                // Only a MEASURED accuracy is raised to the quantization floor. When the phone reported no
                // accuracy, rounding the coordinates is a wire precision loss, not a measurement, so the wire
                // must not invent a 0-11 m figure: the field stays absent, exactly as the phone left it.
                ctx.accuracyMeters?.takeIf { it.isFinite() && it >= 0f && it <= 100_000f }
                    ?.let { put("accuracyMeters", maxOf(it.toDouble(), quantized)) }
            }
        }.also { wire ->
            // Accuracy is optional. Preserve the clock, provenance and fix rather than dropping the whole
            // update when op/id plus uncertainty fields exceed a single ATT write.
            val envelope = JSONObject(wire.toString()).put("op", "context").put("id", Int.MAX_VALUE)
            if (envelope.toString().toByteArray(Charsets.UTF_8).size > 244) wire.remove("accuracyMeters")
        }
    }

    private fun round4(v: Double): Double = Math.round(v * 10_000.0) / 10_000.0

    /** Metres between a coordinate and its 4 dp rounding; ~0 on the grid, up to ~11 m off it. */
    private fun quantizeErrorMeters(lat: Double, lon: Double, rlat: Double, rlon: Double): Double {
        val dLat = (lat - rlat) * 111_320.0
        val dLon = (lon - rlon) * 111_320.0 * Math.cos(Math.toRadians(rlat))
        return Math.sqrt(dLat * dLat + dLon * dLon)
    }

    /**
     * Maps a bare context object (the device wire shape, or a persisted object already version-checked by the
     * caller) to the domain type, reading only present fields.
     *
     * This is a pure field mapping with no schema policy: it maps a trusted object, so it is non-null. The
     * persisted decode [recordingContextFrom] applies the `contextVersion` check before calling here.
     */
    internal fun recordingContextObject(o: JSONObject): RecordingContext =
        RecordingContext(
            startedAtUtcMs = o.optLongOrNull("startedAtUtcMs"),
            contextSyncedAtUtcMs = o.optLongOrNull("contextSyncedAtUtcMs"),
            timezoneId = o.optStringOrNull("timezoneId"),
            timezoneOffsetMinutes = o.optIntOrNull("timezoneOffsetMinutes"),
            latitude = o.optDoubleOrNull("latitude"),
            longitude = o.optDoubleOrNull("longitude"),
            locationFixUtcMs = o.optLongOrNull("locationFixUtcMs"),
            accuracyMeters = o.optDoubleOrNull("accuracyMeters")?.toFloat(),
            // Unknown provenance is treated as APPROXIMATE, never exact: a missing, null, or non-boolean flag
            // means we cannot claim the fix was precise, so the safe default is `true`. Only a genuine JSON
            // boolean can assert exactness, and only when it is actually `false`.
            approximate = o.strictBoolOrNull("approximate") ?: true,
            timeSynchronized = o.strictBoolOrNull("timeSynchronized") ?: false,
            nearbyAddress = o.optStringOrNull("nearbyAddress"),
            geocodingProvider = o.optStringOrNull("geocodingProvider"),
            geocodedAtUtcMs = o.optLongOrNull("geocodedAtUtcMs"),
            clearLocation = o.strictBoolOrNull("clearLocation") ?: false,
            contextVersion = o.strictIntOrNull("contextVersion") ?: 0,
        )

    private fun originJson(origin: NoteOrigin): JSONObject = when (origin) {
        is NoteOrigin.Device -> JSONObject().put("type", "device").put("mac", origin.mac)
        NoteOrigin.Phone -> JSONObject().put("type", "phone")
    }

    private fun suggestionJson(a: SuggestedAction): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("type", a.type.name)
        put("arguments", JSONObject(a.arguments as Map<*, *>))
        put("tier", a.tier.name)
        put("state", a.state.name)
        put("evidence", a.evidence ?: JSONObject.NULL)
    }

    private fun suggestionFrom(j: JSONObject): SuggestedAction = SuggestedAction(
        id = j.getString("id"),
        type = runCatching { ActionType.valueOf(j.getString("type")) }.getOrDefault(ActionType.SUMMARIZE),
        arguments = j.optJSONObject("arguments")?.let { o ->
            buildMap { for (k in o.keys()) put(k, o.optString(k)) }
        } ?: emptyMap(),
        tier = runCatching { ActionTier.valueOf(j.optString("tier")) }.getOrDefault(ActionTier.CONFIRM),
        state = runCatching { ActionState.valueOf(j.optString("state")) }.getOrDefault(ActionState.PENDING),
        evidence = j.optStringOrNull("evidence"),
    )

    private fun reviewFrom(j: JSONObject, segments: List<app.notebuddy.domain.SpeakerSegment>): app.notebuddy.domain.TranscriptReview {
        val corrections = j.optJSONArray("corrections")?.let { arr ->
            List(arr.length()) { i ->
                val c = arr.getJSONObject(i)
                app.notebuddy.domain.TranscriptCorrection(
                    id = c.getString("id"),
                    segment = c.getInt("segment"),
                    start = c.getInt("start"),
                    end = c.getInt("end"),
                    original = c.getString("original"),
                    replacement = c.getString("replacement"),
                    decision = runCatching {
                        app.notebuddy.domain.CorrectionDecision.valueOf(c.optString("decision"))
                    }.getOrDefault(app.notebuddy.domain.CorrectionDecision.PENDING),
                )
            }
                // A correction whose anchor does not lie inside its turn, or whose anchored text no longer
                // matches the raw turn, cannot be rebuilt or learned. The store deliberately tolerates records
                // written by other builds, so a damaged one is dropped at the boundary rather than left to
                // fail loudly deeper in the pipeline (where it would break an otherwise valid review).
                .filter { it.segment in segments.indices && withinRaw(it, segments[it.segment]) }
        } ?: emptyList()
        return app.notebuddy.domain.TranscriptReview(
            approved = j.optBoolean("approved", false),
            corrections = corrections,
            approvedText = j.optStringOrNull("approvedText"),
        )
    }

    private fun withinRaw(
        correction: app.notebuddy.domain.TranscriptCorrection,
        segment: app.notebuddy.domain.SpeakerSegment,
    ): Boolean {
        val raw = segment.rawText ?: segment.text
        return correction.start in 0..raw.length &&
            correction.end in correction.start..raw.length &&
            raw.substring(correction.start, correction.end) == correction.original
    }

    /** [origin] migration: note.json written before 2026-09-27 has `deviceMac` and no `origin`. */
    private fun originFrom(j: JSONObject): NoteOrigin {
        j.optJSONObject("origin")?.let { o ->
            return when (o.optString("type")) {
                "phone" -> NoteOrigin.Phone
                else -> NoteOrigin.Device(o.optString("mac"))
            }
        }
        return NoteOrigin.Device(j.optString("deviceMac"))
    }

    private fun transcriptJson(t: Transcript): JSONObject = JSONObject().apply {
        put("text", t.text)
        put("rawText", t.rawText ?: JSONObject.NULL)
        put("asrModel", t.asrModel)
        put("diarizationModel", t.diarizationModel)
        put("processingMs", t.processingMs)
        put("review", t.review?.let(::reviewJson) ?: JSONObject.NULL)
        put("words", JSONArray().apply {
            for (w in t.words) put(JSONObject().apply {
                put("text", w.text)
                put("startMs", w.startMs)
                put("endMs", w.endMs)
                put("speakerId", w.speakerId ?: JSONObject.NULL)
            })
        })
        put("segments", JSONArray().apply {
            for (s in t.segments) put(JSONObject().apply {
                put("speakerId", s.speakerId)
                put("startMs", s.startMs)
                put("endMs", s.endMs)
                put("text", s.text)
                put("rawText", s.rawText ?: JSONObject.NULL)
            })
        })
        put("speakers", JSONArray().apply {
            for (s in t.speakers) put(JSONObject().apply {
                put("id", s.id)
                put("label", s.label)
                put("personId", s.personId ?: JSONObject.NULL)
                put("identity", s.identity.name)
                put("embeddingModel", s.embeddingModel ?: JSONObject.NULL)
                // The voice embedding is deliberately NOT serialized into the note record: it is derived
                // biometric data and lives only in the excluded speaker-library file. Older encoders wrote it,
                // so decode still reads it for backward compatibility.
                put("excerptStartMs", s.excerptStartMs ?: JSONObject.NULL)
                put("excerptEndMs", s.excerptEndMs ?: JSONObject.NULL)
            })
        })
    }

    private fun reviewJson(review: app.notebuddy.domain.TranscriptReview): JSONObject = JSONObject().apply {
        put("approved", review.approved)
        put("approvedText", review.approvedText ?: JSONObject.NULL)
        put("corrections", JSONArray().apply {
            for (c in review.corrections) put(JSONObject().apply {
                put("id", c.id)
                put("segment", c.segment)
                put("start", c.start)
                put("end", c.end)
                put("original", c.original)
                put("replacement", c.replacement)
                put("decision", c.decision.name)
            })
        })
    }

    /** Reads only known keys, so note.json files written by older builds (with a `sync` object) still load. */
    fun decode(json: JSONObject, fallbackAudio: File): Note {
        val uid = json.getString("uid")
        val transcript = json.optJSONObject("transcript")?.let(::transcriptFrom)
        val audioPath = json.optStringOrNull("audioPath")?.takeIf { File(it).exists() }
            ?: fallbackAudio.takeIf { it.exists() }?.absolutePath
        return Note(
            uid = uid,
            origin = originFrom(json),
            createdAt = Instant.ofEpochMilli(json.optLong("createdAt", 0L)),
            durationMs = json.optLong("durationMs", 0L),
            title = json.optStringOrNull("title"),
            titleIsUserEdited = json.optBoolean("titleIsUserEdited", json.optStringOrNull("title") != null),
            titleProvisional = json.optBoolean("titleProvisional", false),
            summaryStale = json.optBoolean("summaryStale", false),
            actionsStale = json.optBoolean("actionsStale", false),
            reviewDirty = json.optBoolean("reviewDirty", false),
            enrichmentError = json.optStringOrNull("enrichmentError"),
            tags = json.optJSONArray("tags")?.toStringList() ?: emptyList(),
            tagsManuallyAdded = json.optJSONArray("tagsManuallyAdded")?.toStringList() ?: emptyList(),
            status = runCatching { NoteStatus.valueOf(json.optString("status")) }.getOrDefault(NoteStatus.QUEUED),
            audioPath = audioPath,
            transcript = transcript,
            error = json.optStringOrNull("error"),
            summary = json.optStringOrNull("summary"),
            suggestions = json.optJSONArray("suggestions")?.let { arr ->
                List(arr.length()) { i -> suggestionFrom(arr.getJSONObject(i)) }
            } ?: emptyList(),
            recordingContext = recordingContextFrom(json),
        )
    }

    private fun transcriptFrom(j: JSONObject): Transcript {
        val segments = j.optJSONArray("segments")?.let { arr ->
            List(arr.length()) { i ->
                val s = arr.getJSONObject(i)
                SpeakerSegment(
                    speakerId = s.getInt("speakerId"),
                    startMs = s.getLong("startMs"),
                    endMs = s.getLong("endMs"),
                    text = s.getString("text"),
                    rawText = s.optStringOrNull("rawText"),
                )
            }
        } ?: emptyList()
        return Transcript(
            text = j.optString("text"),
            rawText = j.optStringOrNull("rawText"),
            asrModel = j.optString("asrModel"),
            diarizationModel = j.optString("diarizationModel"),
            processingMs = j.optLong("processingMs", 0L),
            review = j.optJSONObject("review")?.let { reviewFrom(it, segments) },
            words = j.optJSONArray("words")?.let { arr ->
                List(arr.length()) { i ->
                    val w = arr.getJSONObject(i)
                    Word(
                        text = w.getString("text"),
                        startMs = w.getLong("startMs"),
                        endMs = w.getLong("endMs"),
                        speakerId = if (w.isNull("speakerId")) null else w.getInt("speakerId"),
                    )
                }
            } ?: emptyList(),
            segments = segments,
            speakers = j.optJSONArray("speakers")?.let { arr ->
                List(arr.length()) { i ->
                    val s = arr.getJSONObject(i)
                    Speaker(
                        id = s.getInt("id"), label = s.getString("label"),
                        personId = s.optStringOrNull("personId"),
                        identity = runCatching { app.notebuddy.domain.SpeakerIdentity.valueOf(s.optString("identity")) }
                            .getOrDefault(app.notebuddy.domain.SpeakerIdentity.UNKNOWN),
                        embeddingModel = s.optStringOrNull("embeddingModel"),
                        // The voice embedding is deliberately NOT serialized into the note record: it is derived
                        // biometric data and lives only in the excluded speaker-library file. Older encoders wrote
                        // it, so decode still reads it for backward compatibility.
                        voiceEmbedding = s.optJSONArray("voiceEmbedding")?.let { values ->
                            List(values.length()) { values.getDouble(it).toFloat() }
                                .takeIf { it.size <= 1024 && it.all(Float::isFinite) }
                        }.orEmpty(),
                        excerptStartMs = if (s.isNull("excerptStartMs")) null else s.getLong("excerptStartMs"),
                        excerptEndMs = if (s.isNull("excerptEndMs")) null else s.getLong("excerptEndMs"),
                    )
                }
            } ?: emptyList(),
        )
    }

}

/** One note's directory: reads and writes note.json, audio.wav and transcript.json. */
internal class NoteStore(private val root: File) {

    fun dir(origin: NoteOrigin, uid: String): File =
        File(root, "${sanitize(NoteCodec.originKey(origin))}_${sanitize(uid)}")

    fun audioFile(origin: NoteOrigin, uid: String): File = File(dir(origin, uid), "audio.wav")

    private fun jsonFile(origin: NoteOrigin, uid: String): File = File(dir(origin, uid), "note.json")

    private fun transcriptFile(origin: NoteOrigin, uid: String): File = File(dir(origin, uid), "transcript.json")

    /** All notes on disk, newest first. Skips unreadable directories rather than throwing. */
    suspend fun loadAll(): List<Note> {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        val out = ArrayList<Note>(dirs.size)
        for (d in dirs) {
            val jf = File(d, "note.json")
            if (!jf.isFile) continue
            runCatching {
                val json = JSONObject(readText(jf))
                NoteCodec.decode(json, File(d, "audio.wav"))
            }.onSuccess { out += it }
        }
        out.sortByDescending { it.createdAt }
        return out
    }

    suspend fun save(note: Note) {
        writeTextAtomic(jsonFile(note.origin, note.uid), NoteCodec.json(note).toString())
        note.transcript?.let { _ ->
            writeTextAtomic(transcriptFile(note.origin, note.uid),
                NoteCodec.json(note).optJSONObject("transcript")!!.toString())
        }
    }

    fun delete(note: Note) {
        dir(note.origin, note.uid).deleteRecursively()
    }

    private fun sanitize(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
}

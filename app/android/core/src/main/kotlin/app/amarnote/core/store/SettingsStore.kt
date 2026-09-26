package app.amarnote.core.store

import app.amarnote.core.util.optStringOrNull
import app.amarnote.core.util.readText
import app.amarnote.core.util.writeTextAtomic
import app.amarnote.domain.ProcessingSettings
import app.amarnote.domain.SyncSettings
import org.json.JSONObject
import java.io.File

/** Settings persistence: a small JSON file in filesDir (no DataStore dependency needed). */
internal class SettingsStore(private val file: File) {

    data class Snapshot(val processing: ProcessingSettings, val sync: SyncSettings)

    suspend fun load(): Snapshot {
        val json = runCatching { JSONObject(readText(file)) }.getOrNull() ?: JSONObject()
        val p = json.optJSONObject("processing") ?: JSONObject()
        val s = json.optJSONObject("sync") ?: JSONObject()
        return Snapshot(
            processing = ProcessingSettings(
                chargingOnly = p.optBoolean("chargingOnly", false),
                deleteFromDeviceAfterTransfer = p.optBoolean("deleteFromDeviceAfterTransfer", false),
            ),
            sync = SyncSettings(
                githubRepo = s.optStringOrNull("githubRepo"),
                branch = s.optString("branch", "main"),
                folder = s.optString("folder", "VoiceNotes"),
                tokenConfigured = false, // set by the service once the Keystore secret is read
                autoSync = s.optBoolean("autoSync", false),
            ),
        )
    }

    suspend fun saveProcessing(p: ProcessingSettings) = update("processing") {
        JSONObject().put("chargingOnly", p.chargingOnly)
            .put("deleteFromDeviceAfterTransfer", p.deleteFromDeviceAfterTransfer)
    }

    suspend fun saveSync(s: SyncSettings) = update("sync") {
        JSONObject().put("githubRepo", s.githubRepo ?: JSONObject.NULL)
            .put("branch", s.branch)
            .put("folder", s.folder)
            .put("autoSync", s.autoSync)
    }

    private suspend fun update(key: String, block: () -> JSONObject) {
        val json = runCatching { JSONObject(readText(file)) }.getOrNull() ?: JSONObject()
        json.put(key, block())
        writeTextAtomic(file, json.toString())
    }
}

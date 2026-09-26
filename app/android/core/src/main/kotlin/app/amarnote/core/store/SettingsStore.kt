package app.amarnote.core.store

import app.amarnote.core.util.readText
import app.amarnote.core.util.writeTextAtomic
import app.amarnote.domain.ProcessingSettings
import org.json.JSONObject
import java.io.File

/** Settings persistence: a small JSON file in filesDir (no DataStore dependency needed). */
internal class SettingsStore(private val file: File) {

    data class Snapshot(val processing: ProcessingSettings)

    suspend fun load(): Snapshot {
        val json = runCatching { JSONObject(readText(file)) }.getOrNull() ?: JSONObject()
        val p = json.optJSONObject("processing") ?: JSONObject()
        return Snapshot(
            processing = ProcessingSettings(
                chargingOnly = p.optBoolean("chargingOnly", false),
                deleteFromDeviceAfterTransfer = p.optBoolean("deleteFromDeviceAfterTransfer", false),
            ),
        )
    }

    suspend fun saveProcessing(p: ProcessingSettings) = update("processing") {
        JSONObject().put("chargingOnly", p.chargingOnly)
            .put("deleteFromDeviceAfterTransfer", p.deleteFromDeviceAfterTransfer)
    }

    private suspend fun update(key: String, block: () -> JSONObject) {
        val json = runCatching { JSONObject(readText(file)) }.getOrNull() ?: JSONObject()
        json.remove("sync")
        json.put(key, block())
        writeTextAtomic(file, json.toString())
    }
}

package app.notebuddy.core.store

import app.notebuddy.core.util.readText
import app.notebuddy.core.util.writeTextAtomic
import app.notebuddy.domain.LlmBackend
import app.notebuddy.domain.ProcessingSettings
import app.notebuddy.domain.SttEngine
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
                sttEngine = runCatching { SttEngine.valueOf(p.optString("sttEngine")) }.getOrDefault(SttEngine.PARAKEET),
                llmBackend = runCatching { LlmBackend.valueOf(p.optString("llmBackend")) }.getOrDefault(LlmBackend.ON_DEVICE),
                remoteLlmUrl = p.optString("remoteLlmUrl", defaults.remoteLlmUrl),
                remoteLlmModel = p.optString("remoteLlmModel", defaults.remoteLlmModel),
                archiveOpus = p.optBoolean("archiveOpus", false),
            ),
        )
    }

    suspend fun saveProcessing(p: ProcessingSettings) = update("processing") {
        JSONObject().put("chargingOnly", p.chargingOnly)
            .put("deleteFromDeviceAfterTransfer", p.deleteFromDeviceAfterTransfer)
            .put("sttEngine", p.sttEngine.name)
            .put("llmBackend", p.llmBackend.name)
            .put("remoteLlmUrl", p.remoteLlmUrl)
            .put("remoteLlmModel", p.remoteLlmModel)
            .put("archiveOpus", p.archiveOpus)
    }

    private companion object {
        /** Defaults for fields the file may not carry yet; kept in one place so load() cannot drift. */
        val defaults = ProcessingSettings(chargingOnly = false, deleteFromDeviceAfterTransfer = false)
    }

    private suspend fun update(key: String, block: () -> JSONObject) {
        val json = runCatching { JSONObject(readText(file)) }.getOrNull() ?: JSONObject()
        json.remove("sync")
        json.put(key, block())
        writeTextAtomic(file, json.toString())
    }
}

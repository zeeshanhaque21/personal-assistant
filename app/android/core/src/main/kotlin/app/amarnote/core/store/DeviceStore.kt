package app.amarnote.core.store

import app.amarnote.core.util.optStringOrNull
import app.amarnote.core.util.readText
import app.amarnote.core.util.writeTextAtomic
import org.json.JSONObject
import java.io.File

/** Persisted device identity: MAC, advertising name and firmware version of the paired device. */
internal class DeviceStore(private val file: File) {

    data class Snapshot(val mac: String?, val name: String?, val firmware: String?)

    suspend fun load(): Snapshot {
        val j = runCatching { JSONObject(readText(file)) }.getOrNull() ?: return Snapshot(null, null, null)
        return Snapshot(j.optStringOrNull("mac"), j.optStringOrNull("name"), j.optStringOrNull("firmware"))
    }

    fun mac(): String? = runCatching { JSONObject(file.readText(Charsets.UTF_8)).optStringOrNull("mac") }.getOrNull()

    suspend fun save(mac: String, name: String?, firmware: String?) {
        val j = JSONObject()
            .put("mac", mac)
            .put("name", name ?: JSONObject.NULL)
            .put("firmware", firmware ?: JSONObject.NULL)
        writeTextAtomic(file, j.toString())
    }

    suspend fun clear() {
        runCatching { file.delete() }
    }
}

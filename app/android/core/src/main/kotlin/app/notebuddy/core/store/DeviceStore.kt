package app.notebuddy.core.store

import app.notebuddy.core.util.optStringOrNull
import app.notebuddy.core.util.readText
import app.notebuddy.core.util.writeTextAtomic
import org.json.JSONObject
import java.io.File

/**
 * Persisted device identity: Wi-Fi MAC (the note key), BLE address (to reconnect), advertising name and firmware
 * version of the paired device.
 */
internal class DeviceStore(private val file: File) {

    data class Snapshot(val mac: String?, val address: String?, val name: String?, val firmware: String?)

    suspend fun load(): Snapshot {
        val j = runCatching { JSONObject(readText(file)) }.getOrNull() ?: return Snapshot(null, null, null, null)
        return Snapshot(j.optStringOrNull("mac"), j.optStringOrNull("address"), j.optStringOrNull("name"), j.optStringOrNull("firmware"))
    }

    fun mac(): String? = field("mac")

    fun address(): String? = field("address")

    private fun field(name: String): String? =
        runCatching { JSONObject(file.readText(Charsets.UTF_8)).optStringOrNull(name) }.getOrNull()

    suspend fun save(mac: String, address: String, name: String?, firmware: String?) {
        val j = JSONObject()
            .put("mac", mac)
            .put("address", address)
            .put("name", name ?: JSONObject.NULL)
            .put("firmware", firmware ?: JSONObject.NULL)
        writeTextAtomic(file, j.toString())
    }

    suspend fun clear() {
        runCatching { file.delete() }
    }
}

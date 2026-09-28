package app.notebuddy.core.llm

import android.content.Context
import app.notebuddy.core.secret.SecretStore
import java.io.File

/**
 * The remote backend's bearer token, kept in the Keystore-backed [SecretStore] rather than in
 * `settings.json` (plan Q15). Exposed to `:app` as strings so the settings screen never touches the store.
 */
object RemoteLlmKey {

    private fun store(context: Context) = SecretStore(File(context.filesDir, "secrets"))

    fun save(context: Context, key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) clear(context) else store(context).put(RemoteLlmBackend.SECRET_KEY, trimmed)
    }

    fun load(context: Context): String = store(context).get(RemoteLlmBackend.SECRET_KEY).orEmpty()

    fun clear(context: Context) = store(context).delete(RemoteLlmBackend.SECRET_KEY)
}

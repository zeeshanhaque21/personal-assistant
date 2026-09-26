package app.amarnote.core.sync

import android.util.Base64
import app.amarnote.core.net.Http
import app.amarnote.core.secret.SecretStore
import app.amarnote.core.store.MarkdownExport
import app.amarnote.core.store.SettingsStore
import app.amarnote.domain.Note
import app.amarnote.domain.SyncRepository
import app.amarnote.domain.SyncSettings
import app.amarnote.domain.SyncState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.time.Instant

/**
 * Pushes each ready note to GitHub as one Markdown file through the Contents API.
 *
 * The token lives in the Keystore ([SecretStore]) under [TOKEN_NAME]. Writes are sequential, one PUT per note
 * at `PUT /repos/{repo}/contents/{folder}/{file}`; a 409/422 means the file changed under us and is retried
 * once with the current sha.
 */
internal class SyncRepositoryImpl(
    private val settingsStore: SettingsStore,
    private val secrets: SecretStore,
    private val noteProvider: suspend (String) -> Note?,
    private val markSynced: suspend (Note, String) -> Unit,
    private val readyUids: suspend () -> List<String>,
    private val onSettingsChanged: suspend () -> Unit,
) : SyncRepository {

    private val _settings = MutableStateFlow(SyncSettings(null, "main", "VoiceNotes", false, false))
    override val settings: StateFlow<SyncSettings> = _settings.asStateFlow()

    fun setInitial(s: SyncSettings) {
        _settings.value = s
    }

    fun refreshTokenFlag() {
        _settings.value = _settings.value.copy(tokenConfigured = secrets.get(TOKEN_NAME) != null)
    }

    private val token: String? get() = secrets.get(TOKEN_NAME)

    override suspend fun configure(
        repo: String,
        branch: String,
        folder: String,
        token: String?,
        autoSync: Boolean,
    ): Result<Unit> = runCatching {
        val repoClean = repo.trim().trim('/').removeSuffix(".git")
        require(repoClean.count { it == '/' } == 1) { "repo must be owner/name" }
        if (!token.isNullOrBlank()) secrets.put(TOKEN_NAME, token.trim())
        val next = SyncSettings(
            githubRepo = repoClean,
            branch = branch.trim().ifEmpty { "main" },
            folder = folder.trim().trim('/').ifEmpty { "VoiceNotes" },
            tokenConfigured = token?.isNotBlank() == true || secrets.get(TOKEN_NAME) != null,
            autoSync = autoSync,
        )
        settingsStore.saveSync(next)
        _settings.value = next
        onSettingsChanged()
    }

    override suspend fun test(): Result<String> = runCatching {
        val s = _settings.value
        val repo = s.githubRepo ?: throw IllegalStateException("no repository configured")
        val tok = token ?: throw IllegalStateException("no token configured")
        val json = getJson("https://api.github.com/repos/$repo", tok)
            ?: throw IllegalStateException("repository not found or token lacks access")
        json.optString("html_url").ifEmpty { "https://github.com/$repo" }
    }

    override suspend fun syncNote(uid: String): Result<Unit> = runCatching {
        val note = noteProvider(uid) ?: throw IllegalArgumentException("note $uid not found")
        push(note)
    }

    override suspend fun syncAll(): Result<Int> = runCatching {
        if (_settings.value.githubRepo == null) throw IllegalStateException("no repository configured")
        if (token == null) throw IllegalStateException("no token configured")
        var count = 0
        for (uid in readyUids()) {
            val note = noteProvider(uid) ?: continue
            push(note)
            count++
        }
        count
    }

    override suspend fun clearToken(): Result<Unit> = runCatching {
        secrets.delete(TOKEN_NAME)
        val next = _settings.value.copy(tokenConfigured = false)
        settingsStore.saveSync(next)
        _settings.value = next
        onSettingsChanged()
    }

    private suspend fun push(note: Note) {
        val s = _settings.value
        val repo = s.githubRepo ?: throw IllegalStateException("no repository configured")
        val tok = token ?: throw IllegalStateException("no token configured")
        val path = "${s.folder}/${MarkdownExport.fileName(note)}"
        val api = "https://api.github.com/repos/$repo/contents/$path"
        val content = MarkdownExport.render(note)

        var attempt = 0
        while (true) {
            attempt++
            val sha = existingSha(api, s.branch, tok)
            val body = JSONObject().apply {
                put("message", "note: ${note.title ?: MarkdownExport.fallbackTitle(note)}")
                put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                put("branch", s.branch)
                if (sha != null) put("sha", sha)
            }.toString()
            val resp = request("PUT", api, tok, body.toRequestBody(JSON))
            if (resp.first == 200 || resp.first == 201) {
                val url = runCatching {
                    JSONObject(resp.second).optJSONObject("content")?.optString("html_url")
                }.getOrNull().orEmpty()
                    .ifEmpty { "https://github.com/$repo/blob/${s.branch}/$path" }
                markSynced(note.copy(sync = SyncState.Synced(Instant.now(), url)), url)
                return
            }
            if ((resp.first == 409 || resp.first == 422) && attempt == 1) {
                delay(300)
                continue
            }
            throw IllegalStateException("GitHub PUT $path failed: HTTP ${resp.first} ${resp.second.take(200)}")
        }
    }

    private suspend fun existingSha(api: String, branch: String, tok: String): String? = withContext(Dispatchers.IO) {
        val resp = request("GET", "$api?ref=$branch", tok, null)
        if (resp.first == 200) {
            runCatching { JSONObject(resp.second).optString("sha") }.getOrNull()?.ifEmpty { null }
        } else {
            null
        }
    }

    private suspend fun getJson(url: String, tok: String): JSONObject? = withContext(Dispatchers.IO) {
        val resp = request("GET", url, tok, null)
        if (resp.first == 200) runCatching { JSONObject(resp.second) }.getOrNull() else null
    }

    private fun request(method: String, url: String, tok: String, body: RequestBody?): Pair<Int, String> {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $tok")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "AmarNote-Android")
        when (method) {
            "GET" -> builder.get()
            "PUT" -> builder.put(body ?: ByteArray(0).toRequestBody(JSON))
        }
        Http.client.newCall(builder.build()).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    companion object {
        private const val TOKEN_NAME = "github_token"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

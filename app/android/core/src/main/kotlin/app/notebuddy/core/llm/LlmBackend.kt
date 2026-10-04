package app.notebuddy.core.llm

import android.content.Context
import android.util.Log
import app.notebuddy.core.model.ModelCatalog
import app.notebuddy.core.secret.SecretStore
import app.notebuddy.domain.LlmBackend as LlmBackendChoice
import app.notebuddy.domain.ProcessingSettings
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.ensureActive

/** One tool call the model asked for, already decoded to a JSON object string. */
data class LlmToolCall(val name: String, val argumentsJson: String)

/** One completion request. [tools] true offers the `run_intent` tool; false is plain text (summaries). */
data class LlmRequest(
    val system: String,
    val prompt: String,
    val tools: Boolean = false,
    val maxOutputTokens: Int = 512,
)

data class LlmReply(val text: String, val toolCalls: List<LlmToolCall>, val backendLabel: String)

/**
 * The two backends behind one interface (plan Q3/Q14): on-device LiteRT-LM and the provider-compatible
 * `/v1/chat/completions` endpoint. Both are blocking; callers run them off the main thread.
 */
interface LlmBackend : Closeable {
    val label: String
    fun complete(request: LlmRequest): LlmReply
    fun complete(request: LlmRequest, cancellation: kotlinx.coroutines.Job?): LlmReply {
        cancellation?.ensureActive()
        return complete(request).also { cancellation?.ensureActive() }
    }
    override fun close() {}
}

/**
 * Picks the backend for [settings]: [LlmBackend.AUTO] prefers on-device and falls back to the remote
 * endpoint when the on-device model is missing or fails to load. [forceRemote] is the per-note
 * "re-run on remote" path (plan Q3).
 */
internal object LlmBackends {

    private const val TAG = "LlmBackends"

    /** Cached on-device backend: engine load is ~1-16 s, so it is opened once and kept for the process. */
    @Volatile
    private var onDevice: LlmBackend? = null

    fun forSettings(
        context: Context,
        settings: ProcessingSettings,
        secrets: SecretStore?,
        forceRemote: Boolean = false,
    ): LlmBackend {
        val remote = RemoteLlmBackend(settings, secrets)
        if (forceRemote || settings.llmBackend == LlmBackendChoice.REMOTE) return remote
        val local = onDevice(context) ?: return remote
        if (settings.llmBackend == LlmBackendChoice.AUTO) {
            // AUTO: keep the on-device engine and fall back to the remote one per request, so a window that
            // fails on-device still produces actions rather than an empty note.
            return AutoLlmBackend(local, remote)
        }
        return local
    }

    /** Opens (or returns) the on-device engine, or null when its model file is not on the device. */
    @Synchronized
    fun onDevice(context: Context): LlmBackend? {
        onDevice?.let { return it }
        val model = modelFile(context) ?: run {
            Log.w(TAG, "no on-device LLM weights present")
            return null
        }
        return runCatching { OnDeviceLlmBackend(model) }
            .onFailure { Log.w(TAG, "on-device LLM failed to load", it) }
            .getOrNull()
            ?.also { onDevice = it }
    }

    /** The pinned default weights, else the first selectable alternative that is actually on disk. */
    fun modelFile(context: Context): File? {
        val dir = File(context.filesDir, "models/llm")
        val candidates = listOf(ModelCatalog.LLM_DEFAULT) + ModelCatalog.LLM_CHOICES
        return candidates.map { File(dir, it.fileName) }
            .firstOrNull { it.isFile && it.length() > MIN_MODEL_BYTES }
    }

    /** Anything smaller than a few hundred MB cannot be a usable `.litertlm` (LlmModelFile checks the header too). */
    private const val MIN_MODEL_BYTES = 100L * 1024 * 1024
}

/** On-device first, remote on failure (plan Q3: `AUTO`). */
private class AutoLlmBackend(
    private val local: LlmBackend,
    private val remote: LlmBackend,
) : LlmBackend {
    override val label: String get() = "auto(${local.label})"

    override fun complete(request: LlmRequest): LlmReply = runCatching { local.complete(request) }
        .getOrElse {
            if (it is java.util.concurrent.CancellationException) throw it
            Log.w("LlmBackends", "on-device backend failed, falling back to remote", it)
            remote.complete(request)
        }

    override fun complete(request: LlmRequest, cancellation: kotlinx.coroutines.Job?): LlmReply =
        try { local.complete(request, cancellation) } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            cancellation?.ensureActive()
            remote.complete(request, cancellation)
        }
}

package app.notebuddy.core.model

import android.util.Log
import app.notebuddy.core.net.Http
import app.notebuddy.core.util.DownloadStopped
import app.notebuddy.core.util.sha256Hex
import app.notebuddy.domain.ModelRepository
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.ModelStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

/**
 * Downloads and verifies the model files into [modelsDir].
 *
 * Resume: a partial keeps its bytes in `<name>.part`, and the next attempt continues from there with a
 * `Range: bytes=N-` header.
 * Dev shortcut: a correctly hashed file already present in [devModelDir] is moved in instead of downloaded,
 * so an offline phone with a sideloaded model works without network.
 */
internal class ModelRepositoryImpl(
    private val modelsDir: File,
    private val devModelDir: File?,
    private val scope: CoroutineScope,
) : ModelRepository {

    private val groups = ModelCatalog.groups

    /** Groups that gate [allReady]; optional ones (live-preview STT) download but never block onboarding. */
    private val required = groups.filter { !it.optional }

    private val byId = MutableStateFlow(
        groups.associate { g ->
            g.id to ModelStatus(
                id = g.id,
                displayName = g.displayName,
                purpose = g.purpose,
                sizeBytes = g.sizeBytes,
                state = if (isComplete(g)) ModelState.READY else ModelState.MISSING,
                progress = null,
                error = null,
            )
        },
    )

    override val models: StateFlow<List<ModelStatus>> =
        MutableStateFlow(groups.map { byId.value.getValue(it.id) }).also { out ->
            scope.launch { byId.collect { map -> out.value = groups.map { map.getValue(it.id) } } }
        }.asStateFlow()

    override val allReady: StateFlow<Boolean> =
        MutableStateFlow(ready()).also { out ->
            scope.launch {
                models.collect { list ->
                    out.value = list.filter { m -> required.any { it.id == m.id } }
                        .all { it.state == ModelState.READY }
                }
            }
        }.asStateFlow()

    private var job: Job? = null

    fun file(f: ModelCatalog.FileSpec) = File(modelsDir, f.name)

    /** The directory holding every model file. */
    val dir: File get() = modelsDir

    /** Model directory path for a file name, used by the diarizer/STT loaders. */
    fun path(name: String): File = File(modelsDir, name)

    private fun part(f: ModelCatalog.FileSpec) = File(modelsDir, f.name + ".part")

    private fun isComplete(g: ModelCatalog.Group): Boolean =
        g.files.all { file(it).isFile && file(it).length() == it.bytes }

    /** True when a group's files are all present in the sideload directory but not yet copied into [modelsDir]. */
    private fun sideloaded(g: ModelCatalog.Group): Boolean {
        val dir = devModelDir ?: return false
        return g.files.all { f ->
            val external = File(dir, f.name)
            external.isFile && external.length() == f.bytes && !(file(f).isFile && file(f).length() == f.bytes)
        }
    }

    /** True once every required (non-optional) model file is present at the right size. */
    fun ready(): Boolean = required.all { isComplete(it) }

    /**
     * True when model bytes exist on disk but a group is not complete: a download began and did not finish, or a
     * whole group is sitting in the sideload directory and only needs copying in. Gates the resume-on-boot.
     */
    fun downloadStarted(): Boolean =
        !ready() && ModelCatalog.files.any { file(it).isFile || part(it).isFile } || groups.any { sideloaded(it) }

    override suspend fun downloadAll(): Result<Unit> = runCatching {
        val running = job
        if (running?.isActive == true) return@runCatching
        val work = scope.launch {
            for (g in groups) {
                if (isComplete(g)) {
                    update(g.id) { it.copy(state = ModelState.READY, progress = null, error = null) }
                    continue
                }
                try {
                    for (f in g.files) {
                        if (file(f).isFile && file(f).length() == f.bytes) continue
                        fetch(f) { p -> setDownloading(g.id, p) }
                    }
                    if (!isComplete(g)) throw IOException("${g.id}: files incomplete after download")
                    update(g.id) { it.copy(state = ModelState.READY, progress = null, error = null) }
                } catch (_: DownloadStopped) {
                    update(g.id) { it.copy(state = ModelState.MISSING, progress = null, error = null) }
                    return@launch
                } catch (t: Throwable) {
                    Log.w(TAG, "download failed for ${g.id}", t)
                    update(g.id) {
                        it.copy(state = ModelState.FAILED, progress = null, error = t.message ?: t.javaClass.simpleName)
                    }
                    throw t
                }
            }
        }
        job = work
        work.join()
        if (groups.any { byId.value.getValue(it.id).state == ModelState.FAILED }) {
            throw IOException("model download failed")
        }
    }

    override suspend fun cancel() {
        job?.cancel()
        withContext(Dispatchers.IO) {
            modelsDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }

    override suspend fun delete(id: String): Result<Unit> = runCatching {
        val g = ModelCatalog.byId(id) ?: throw IllegalArgumentException("unknown model $id")
        withContext(Dispatchers.IO) { g.files.forEach { file(it).delete(); part(it).delete() } }
        update(id) { it.copy(state = ModelState.MISSING, progress = null, error = null) }
    }

    private suspend fun fetch(f: ModelCatalog.FileSpec, onProgress: (Float) -> Unit) {
        withContext(Dispatchers.IO) {
            modelsDir.mkdirs()

            // Dev shortcut: a verified copy outside the app is copied in, no network needed.
            val external = devModelDir?.let { File(it, f.name) }
            if (external != null && external.isFile && external.length() == f.bytes &&
                sha256Hex(external) == f.sha256
            ) {
                Log.i(TAG, "using sideloaded ${f.name} from ${external.path}")
                external.copyTo(file(f), overwrite = true)
                onProgress(1f)
                return@withContext
            }

            val target = file(f)
            val partial = part(f)
            var offset = if (partial.isFile) partial.length() else 0L
            if (offset >= f.bytes) {
                partial.delete()
                offset = 0L
            }

            onProgress(offset.toFloat() / f.bytes)
            val first = Request.Builder()
                .url(f.url)
                .header("User-Agent", "NoteBuddy-Android")
                .apply { if (offset > 0) header("Range", "bytes=$offset-") }
                .build()

            Http.streaming.newCall(first).execute().use { resp ->
                if (resp.code == 416) {
                    partial.delete()
                    offset = 0L
                    throw IOException("${f.name}: server rejected range, retry from zero")
                }
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for ${f.name}")
                val body = resp.body ?: throw IOException("empty body for ${f.name}")
                val append = resp.code == 206
                if (!append) offset = 0L
                RandomAccessFile(partial, "rw").use { raf ->
                    if (append) raf.seek(offset) else raf.setLength(0)
                    body.byteStream().use { input ->
                        val buf = ByteArray(1 shl 16)
                        var written = offset
                        var lastReport = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            written += n
                            if (written - lastReport >= (1 shl 20) || written >= f.bytes) {
                                onProgress((written.toFloat() / f.bytes).coerceIn(0f, 1f))
                                lastReport = written
                            }
                        }
                        raf.fd.sync()
                    }
                }
            }

            if (partial.length() != f.bytes) {
                throw IOException("${f.name}: got ${partial.length()} bytes, expected ${f.bytes}")
            }
            onProgress(0.99f)
            if (sha256Hex(partial) != f.sha256) {
                partial.delete()
                throw IOException("${f.name}: sha256 mismatch")
            }
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                partial.delete()
            }
            onProgress(1f)
        }
    }

    private fun setDownloading(groupId: String, fraction: Float) {
        val map = byId.value.toMutableMap()
        val cur = map[groupId] ?: return
        map[groupId] = cur.copy(state = ModelState.DOWNLOADING, progress = fraction, error = null)
        byId.value = map
    }

    private fun update(groupId: String, block: (ModelStatus) -> ModelStatus) {
        val map = byId.value.toMutableMap()
        map[groupId] = block(map.getValue(groupId))
        byId.value = map
    }

    companion object {
        private const val TAG = "NoteBuddyModels"
    }
}

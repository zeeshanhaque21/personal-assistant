package app.notebuddy.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.notebuddy.BuildConfig
import app.notebuddy.core.store.NoteShareExport
import app.notebuddy.core.store.NoteSharePlan
import app.notebuddy.core.store.ShareFileStager
import app.notebuddy.core.store.ShareMode
import app.notebuddy.core.store.ShareStagingException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** A staged, immutable share ready to be handed to the system chooser. */
data class PreparedShare(
    val shareId: String,
    val directory: File,
    val mode: ShareMode,
    val uris: List<Uri>,
    val mimeTypes: List<String>,
    val subject: String,
    val message: String,
)

/**
 * Stages combined audio + transcript exports and exposes them through a read-only FileProvider.
 *
 * Layout: `cacheDir/share-exports/<shareId>/` holds one immutable copy per share. Nothing outside this
 * directory is ever exposed, so the private note store, voiceprints and internal files cannot leak.
 *
 * Lifecycle:
 * - [stage] copies off the UI thread and validates the audio before staging.
 * - Old exports are pruned by [pruneOldExports], which keeps any directory newer than [KEEP_MS] so an
 *   in-flight delivery (the chooser target may read the URI seconds later) is never deleted underneath.
 * - Each share gets a unique id, so a new share never overwrites a previous one still being delivered.
 */
class NoteShareManager(context: Context) {

    private val app: Context = context.applicationContext

    /** Root of every staged export; also the only FileProvider-exposed root. */
    val exportsRoot: File = File(app.cacheDir, "share-exports")

    /** The export root may not exist until the first share; measure its existing filesystem parent. */
    val availableBytes: Long get() = availableShareBytes(app.cacheDir)

    /**
     * Copies the plan's attachments into a fresh immutable directory, then maps them to FileProvider URIs.
     * See [ShareFileStager] for the byte-level guarantees; this wrapper only handles Android specifics.
     */
    suspend fun stage(plan: NoteSharePlan): PreparedShare = withContext(Dispatchers.IO) {
        val shareId = UUID.randomUUID().toString()
        val dir = File(exportsRoot, shareId).apply { mkdirs() }
        try {
            val usable = exportsRoot.usableSpace
            val needed = plan.totalBytes + STAGING_MARGIN
            if (usable in 1 until needed) {
                throw ShareFailure("Not enough free space to prepare this share.")
            }
            val staged = ShareFileStager.stage(plan, dir)
            val pairs = staged.map { FileProvider.getUriForFile(app, authority(), it.file) to it.mimeType }
            PreparedShare(
                shareId = shareId,
                directory = dir,
                mode = plan.mode,
                uris = pairs.map { it.first },
                mimeTypes = pairs.map { it.second },
                subject = plan.subject,
                message = plan.message,
            )
        } catch (e: ShareStagingException) {
            dir.deleteRecursively()
            throw ShareFailure(e.message ?: "Could not prepare this share.")
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    /**
     * Builds the chooser intent for a prepared share.
     * - Two attachments -> ACTION_SEND_MULTIPLE with both MIME types.
     * - One attachment (zip or audio-only) -> ACTION_SEND.
     * Every URI is granted read access to whichever app the user picks.
     */
    fun buildSendIntent(prepared: PreparedShare): Intent {
        val multiple = prepared.uris.size > 1
        val intent = if (multiple) {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(prepared.uris))
                putStringArrayListExtra(Intent.EXTRA_MIME_TYPES, ArrayList(prepared.mimeTypes))
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = prepared.mimeTypes.firstOrNull() ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, prepared.uris.first())
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, prepared.subject)
        if (prepared.message.isNotBlank()) intent.putExtra(Intent.EXTRA_TEXT, prepared.message)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // ClipData grants are what receivers actually get; grant per-item so both attachments travel.
        val clip = ClipData.newRawUri("note-audio", prepared.uris.first())
        for (i in 1 until prepared.uris.size) clip.addItem(ClipData.Item(prepared.uris[i]))
        intent.clipData = clip
        return intent
    }

    /** Deletes export directories that have had ample time to be delivered. */
    fun pruneOldExports(now: Long = System.currentTimeMillis()) {
        val children = exportsRoot.listFiles() ?: return
        for (dir in children) {
            if (!dir.isDirectory) continue
            val age = now - dir.lastModified()
            if (age > KEEP_MS) dir.deleteRecursively()
        }
    }

    private fun authority(): String = "${BuildConfig.APPLICATION_ID}.share.fileprovider"

    companion object {
        /** Keep staging-space margin on top of the raw payload. */
        const val STAGING_MARGIN = 8L * 1024 * 1024
        /** Export dirs younger than this are never pruned: a delivery may still be reading them. */
        const val KEEP_MS = 30L * 60 * 1000
    }
}

/** A share could not be staged; the message is user-facing. */
class ShareFailure(message: String) : Exception(message)

internal fun availableShareBytes(cacheDir: File): Long = cacheDir.usableSpace

package app.notebuddy.core.store

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One file written into the staging directory, with the MIME type a share should advertise. */
data class StagedFile(val file: File, val mimeType: String)

/** A share could not be staged. The [message] is user-facing. */
class ShareStagingException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Pure file-staging for a share: copies the verified audio, writes the UTF-8 transcript document, and
 * builds the ZIP compatibility bundle. No Android types, so this is JVM-testable and the exact bytes a
 * receiver would get can be read back and verified.
 *
 * Guarantees enforced here (gate B1/B2/B5):
 * - The audio copy is byte-complete or the whole stage fails; a truncated WAV is never shared.
 * - The transcript is written as UTF-8, so non-ASCII text survives the round trip.
 * - The ZIP contains exactly two entries: the audio and the transcript.
 * - Only files created under [targetDir] are returned; nothing else is moved or linked.
 */
object ShareFileStager {

    fun stage(plan: NoteSharePlan, targetDir: File): List<StagedFile> {
        plan.blockedReason?.let { throw ShareStagingException(it) }
        if (plan.attachments.isEmpty()) throw ShareStagingException("Nothing to share for this note.")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw ShareStagingException("Could not create the export directory.")
        }

        return when (plan.mode) {
            ShareMode.AUDIO_AND_TRANSCRIPT -> {
                val audio = plan.attachments.first { it.mimeType != NoteShareExport.TEXT_MIME }
                val doc = plan.transcript ?: throw ShareStagingException("Transcript missing from a complete share.")
                val audioOut = File(targetDir, audio.fileName)
                copyAudio(audio.sourcePath, audioOut)
                val txtOut = File(targetDir, doc.fileName)
                txtOut.writeText(doc.text, Charsets.UTF_8)
                listOf(
                    StagedFile(audioOut, NoteShareExport.AUDIO_MIME),
                    StagedFile(txtOut, NoteShareExport.TEXT_MIME),
                )
            }

            ShareMode.ZIP_FALLBACK -> {
                val audio = plan.attachments.first { it.mimeType != NoteShareExport.ZIP_MIME }
                val doc = plan.transcript ?: throw ShareStagingException("Transcript missing from a zip share.")
                val zipName = plan.attachments.first { it.mimeType == NoteShareExport.ZIP_MIME }.fileName
                val zip = File(targetDir, zipName)
                writeZip(zip, audio.sourcePath, audio.fileName, doc.fileName, doc.text)
                listOf(StagedFile(zip, NoteShareExport.ZIP_MIME))
            }

            ShareMode.AUDIO_ONLY -> {
                val audio = plan.attachments.first()
                val audioOut = File(targetDir, audio.fileName)
                copyAudio(audio.sourcePath, audioOut)
                listOf(StagedFile(audioOut, NoteShareExport.AUDIO_MIME))
            }
        }
    }

    /** Builds the ZIP with exactly two entries (audio, transcript); used directly by the smoke test. */
    fun writeZip(zip: File, audioPath: String, audioName: String, txtName: String, transcript: String) {
        ZipOutputStream(FileOutputStream(zip).buffered()).use { zos ->
            zos.putNextEntry(ZipEntry(audioName))
            FileInputStream(File(audioPath)).use { it.copyTo(zos) }
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(txtName))
            zos.write(transcript.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    private fun copyAudio(sourcePath: String, target: File) {
        // Re-validate at staging time to close the time-of-check race: the file may have vanished or been
        // replaced with a temp artifact between planning (off the UI thread) and this copy.
        when (val v = NoteShareExport.validateAudioFile(sourcePath)) {
            is NoteShareExport.AudioValidation.Usable -> Unit
            is NoteShareExport.AudioValidation.Unavailable ->
                throw ShareStagingException("The audio file is ${v.reason}.")
        }
        val source = File(sourcePath)
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(BUFFER)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        total += n
                    }
                    if (total <= 0L) throw ShareStagingException("The audio file could not be read.")
                }
            }
        } catch (e: ShareStagingException) {
            target.delete()
            throw e
        } catch (e: Exception) {
            target.delete()
            throw ShareStagingException("The audio file could not be read.", e)
        }
        if (target.length() != source.length()) {
            target.delete()
            throw ShareStagingException("The audio copy was incomplete.")
        }
    }

    private const val BUFFER = 64 * 1024
}

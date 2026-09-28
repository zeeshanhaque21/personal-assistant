/*
 * Per-window checkpoint for the streaming pipeline.
 *
 * A 77-minute note takes tens of minutes on this phone, and Samsung Device Health force-stops the app when the AP
 * runs hot (`EXCESSIVE_CPU_KILL`), so a run that only writes at the end loses everything. After every decode window
 * the queue writes this file next to the audio; on the next start the pipeline reloads it and continues from the
 * last window instead of from zero. It is deleted when the note reaches READY.
 *
 * The STT state is the whole checkpoint: it carries the chunk cursor and the words decoded so far, and `done` says
 * whether transcription finished. Diarization restarts from zero (its output is deterministic, proven bit-identical
 * in P0), and ALIGN is fast enough to always rerun, so neither needs its own state.
 */
package app.notebuddy.core.queue

import android.util.Log
import app.notebuddy.core.stt.SttStreamState
import org.json.JSONObject
import java.io.File

internal class PipelineCheckpoint(
    /** Byte length and mtime of the audio when the checkpoint was written; a mismatch means start over. */
    val audioBytes: Long,
    val audioModified: Long,
    val stt: SttStreamState?,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", VERSION)
        put("audioBytes", audioBytes)
        put("audioModified", audioModified)
        put("stt", stt?.toJson() ?: JSONObject.NULL)
    }

    /** Writes atomically: a kill during the write leaves the previous checkpoint, never a truncated one. */
    fun save(file: File) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(toJson().toString())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    companion object {
        private const val VERSION = 1
        private const val TAG = "NoteBuddyQueue"

        /**
         * Reads [file], or null when there is nothing to resume. A checkpoint from a different audio file (a note
         * that was re-transferred, or a stale file left by an earlier reprocess) is ignored rather than trusted.
         */
        fun read(file: File, audioBytes: Long, audioModified: Long): PipelineCheckpoint? {
            if (!file.isFile) return null
            return try {
                val o = JSONObject(file.readText())
                if (o.optInt("version") != VERSION) return null
                if (o.optLong("audioBytes") != audioBytes || o.optLong("audioModified") != audioModified) {
                    Log.i(TAG, "ignoring checkpoint for a different audio file")
                    return null
                }
                val stt = o.optJSONObject("stt")?.let { SttStreamState.fromJson(it) }
                PipelineCheckpoint(audioBytes, audioModified, stt)
            } catch (t: Throwable) {
                Log.w(TAG, "unreadable checkpoint; starting over", t)
                null
            }
        }

        fun file(dir: File): File = File(dir, "checkpoint.json")
    }
}

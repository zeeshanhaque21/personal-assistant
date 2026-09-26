package app.amarnote.core.store

import app.amarnote.core.util.formatTimestamp
import app.amarnote.core.util.slugify
import app.amarnote.domain.Note
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Markdown rendering shared by GitHub sync and NotesRepository.exportMarkdown.
 *
 * Format: YAML front matter, then one paragraph per speaker segment, "**Speaker 1** [0:03]: text".
 */
object MarkdownExport {

    const val ASR_MODEL = "parakeet-tdt-0.6b-v3-int8"
    const val DIARIZATION_MODEL = "nemotron-3-diarization-fp16"

    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    /** File name for the synced note: "<yyyy-MM-dd>-<slug>-<uid>.md". */
    fun fileName(note: Note): String {
        val date = note.createdAt.atZone(ZoneId.systemDefault()).toLocalDate().format(DATE)
        val slug = slugify(note.title ?: fallbackTitle(note))
        return "$date-$slug-${note.uid}.md"
    }

    /** Title fallback when the user has not set one: the first six words of the transcript. */
    fun fallbackTitle(note: Note): String {
        val text = note.transcript?.text?.trim().orEmpty()
        if (text.isEmpty()) return "Voice note"
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.take(6).joinToString(" ").ifEmpty { "Voice note" }
    }

    fun render(note: Note): String {
        val t = note.transcript
        val zone = ZoneId.systemDefault()
        val created = note.createdAt.atZone(zone)
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("title: \"").append(yamlEscape(note.title ?: fallbackTitle(note))).append("\"\n")
        sb.append("created: ").append(created.format(ISO)).append("\n")
        sb.append("duration: ").append(note.durationMs).append("\n")
        sb.append("device: ").append(note.deviceMac).append("\n")
        val speakers = t?.speakers?.joinToString(", ") { it.label } ?: ""
        sb.append("speakers: [").append(speakers).append("]\n")
        sb.append("tags: [").append(note.tags.joinToString(", ") { "\"${yamlEscape(it)}\"" }).append("]\n")
        sb.append("asr_model: ").append(t?.asrModel?.ifEmpty { ASR_MODEL } ?: ASR_MODEL).append("\n")
        sb.append("diarization_model: ")
            .append(t?.diarizationModel?.ifEmpty { DIARIZATION_MODEL } ?: DIARIZATION_MODEL).append("\n")
        sb.append("source: amar-note-phone\n")
        sb.append("---\n\n")
        val title = note.title ?: fallbackTitle(note)
        sb.append("# ").append(title).append("\n\n")
        val segments = t?.segments.orEmpty()
        if (segments.isEmpty()) {
            val body = t?.text?.trim().orEmpty().ifEmpty { "_No transcript._" }
            sb.append(body).append("\n")
        } else {
            for (s in segments) {
                val label = t?.speakers?.firstOrNull { it.id == s.speakerId }?.label ?: "Speaker ${s.speakerId + 1}"
                sb.append("**").append(label).append("** [").append(formatTimestamp(s.startMs))
                    .append("]: ").append(s.text.trim()).append("\n\n")
            }
        }
        return sb.toString()
    }

    private fun yamlEscape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}

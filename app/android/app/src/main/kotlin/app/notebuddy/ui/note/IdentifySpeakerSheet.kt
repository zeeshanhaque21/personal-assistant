package app.notebuddy.ui.note

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.Note
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerIdentity
import app.notebuddy.domain.SpeakerPerson
import app.notebuddy.domain.needsIdentification
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.GlassTextField
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.components.SpeakerAvatar
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.style.TextOverflow

/** Short human phrase for a speaker's current identity state, shown beside their name. */
internal fun identityNote(speaker: Speaker): String? = when (speaker.identity) {
    SpeakerIdentity.CONFIRMED -> "Remembered voice"
    SpeakerIdentity.MATCHED -> "Possible match - confirm or correct"
    // Named for this note only; no cross-recording voice was stored or should be claimed.
    SpeakerIdentity.LABELED -> "Named on this note only - voice not remembered"
    // No voice model or unusable audio: per-note label only, no cross-recording recognition.
    SpeakerIdentity.UNAVAILABLE -> "No recognized voice - name only for this note"
    SpeakerIdentity.UNKNOWN -> null
}

internal fun voiceEnrollmentFeedback(rememberVoice: Boolean, saved: Speaker?): String? =
    if (rememberVoice && saved?.identity != SpeakerIdentity.CONFIRMED)
        "Name saved for this note only. Voice not remembered. Check the speaker voice model and use a longer, clear single-speaker sample, then try again."
    else null

/**
 * Identity sheet: plays a short isolated excerpt of the speaker, assigns them to an existing person, names
 * them with explicit "remember this voice across recordings", leaves them unknown, or corrects a proposed
 * match. It never merges two people and never trains from a match.
 */
@Composable
internal fun IdentifySpeakerSheet(note: Note, speaker: Speaker, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    val context = LocalContext.current

    var people by remember { mutableStateOf<List<SpeakerPerson>>(emptyList()) }
    LaunchedEffect(note.uid, speaker.id) { people = runCatching { services.notes.knownSpeakers() }.getOrDefault(emptyList()) }

    var name by remember(speaker.id) { mutableStateOf(speaker.label) }
    // Enrollment is opt-in only: the toggle never starts ON from an existing identity, so a save never
    // trains the library (or re-writes an existing example) unless the user explicitly turns this on.
    var rememberVoice by remember(speaker.id) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    // A dedicated short player so the excerpt is playable without leaving the sheet.
    val player = rememberPlayer(note.audioPath, note.durationMs)
    val recordedExcerpt = speaker.excerptStartMs != null && speaker.excerptEndMs != null

    fun playExcerpt() {
        if (!player.ready) return
        val start = speaker.excerptStartMs ?: 0L
        if (player.playing) player.pause() else {
            player.seekTo(start)
            player.toggle()
        }
    }

    fun assign(person: SpeakerPerson?) {
        val target = person?.name ?: name.trim()
        if (target.isEmpty()) return
        busy = true
        scope.launch {
            // Enrollment is only ever reached through the explicit "Remember this voice" toggle. A plain
            // rename/assign (toggle OFF) updates the label and person link but never writes a voice example.
            val call = if (rememberVoice) {
                services.notes.rememberSpeakerVoice(note.uid, speaker.id, person?.id, target)
            } else {
                services.notes.identifySpeaker(note.uid, speaker.id, person?.id, target)
            }
            call.fold(
                onSuccess = {
                    val saved = services.notes.notes.value.firstOrNull { it.uid == note.uid }
                        ?.transcript?.speakers?.firstOrNull { it.id == speaker.id }
                    val feedback = voiceEnrollmentFeedback(rememberVoice, saved)
                    if (feedback != null) {
                        busy = false
                        messenger.show(feedback)
                    } else {
                        sheets.hide()
                    }
                },
                onFailure = { busy = false; messenger.show(it.message ?: "Could not save this name") },
            )
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        SpeakerAvatar(speaker.id, name.ifBlank { speaker.label }, size = 36)
        Spacer(Modifier.width(Space.s))
        Text("Who is this speaker?", style = MaterialTheme.typography.titleLarge, color = c.textPrimary)
    }
    Spacer(Modifier.height(Space.xs))
    Text(
        identityNote(speaker) ?: "Name this voice for this note, or remember it across recordings.",
        style = MaterialTheme.typography.bodyMedium,
        color = c.textSecondary,
    )

    Spacer(Modifier.height(Space.m))
    if (recordedExcerpt) {
        SecondaryButton(
            if (player.playing) "Stop excerpt" else "Play a short excerpt",
            onClick = ::playExcerpt,
            icon = if (player.playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
            enabled = player.ready,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.xs))
        Text("An isolated clip of this voice, played from this phone.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
    } else if (note.audioPath != null) {
        Text(
            "No isolated excerpt was saved for this speaker, so cross-recording recognition is not available here.",
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
        )
    }

    if (people.isNotEmpty()) {
        Spacer(Modifier.height(Space.l))
        SectionLabel("Assign to a remembered person")
        Spacer(Modifier.height(Space.xs))
        people.forEach { person ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(app.notebuddy.ui.theme.Radius.s))
                    .clickable(enabled = !busy, role = Role.Button) { assign(person) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = Space.xxs, vertical = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpeakerAvatar(person.name.hashCode(), person.name, size = 28)
                Spacer(Modifier.width(Space.s))
                Column(Modifier.weight(1f)) {
                    Text(person.name, style = MaterialTheme.typography.titleSmall, color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (person.sourceCount >= 2) "${person.sourceCount} recordings" else "1 recording so far",
                        style = MaterialTheme.typography.bodySmall,
                        color = c.textSecondary,
                    )
                }
            }
        }
        Spacer(Modifier.height(Space.l))
        SectionLabel("Or name a new person")
    } else {
        Spacer(Modifier.height(Space.l))
        SectionLabel("Name this speaker")
    }
    Spacer(Modifier.height(Space.xs))
    GlassTextField(value = name, onValueChange = { name = it }, label = "Name", isError = name.isBlank())
    Spacer(Modifier.height(Space.s))
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(app.notebuddy.ui.theme.Radius.s))
            .clickable(role = Role.Checkbox) { rememberVoice = !rememberVoice }
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Switch(checked = rememberVoice, onCheckedChange = { rememberVoice = it })
        Spacer(Modifier.width(Space.s))
        Column(Modifier.weight(1f)) {
            Text("Remember this voice across recordings", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
            Text("Stores a voice example on this phone only. Never sent anywhere.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
        }
    }

    Spacer(Modifier.height(Space.l))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Leave unknown", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        PrimaryButton(
            "Save",
            onClick = {
                if (rememberVoice) assign(null)
                else {
                    busy = true
                    scope.launch {
                        services.notes.renameSpeaker(note.uid, speaker.id, name.trim()).fold(
                            onSuccess = { sheets.hide() },
                            onFailure = { busy = false; messenger.show(it.message ?: "Could not save this name") },
                        )
                    }
                }
            },
            enabled = !busy && name.isNotBlank(),
            modifier = Modifier.weight(1f),
        )
    }
    if (speaker.identity == SpeakerIdentity.MATCHED) {
        Spacer(Modifier.height(Space.s))
        QuietButton("Not this person", onClick = { name = ""; rememberVoice = false }, color = c.danger, alignStart = true)
    }
    // Keep the Compose player alive for the sheet's lifetime without leaking on dismiss.
    LaunchedEffect(Unit) { /* no-op: player disposed by rememberPlayer's DisposableEffect */ }
}

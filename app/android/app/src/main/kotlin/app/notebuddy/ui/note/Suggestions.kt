package app.notebuddy.ui.note

import app.notebuddy.core.actions.eventWhen
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.EventNote
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.notebuddy.domain.ActionState
import app.notebuddy.domain.ActionType
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.SuggestedAction
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import kotlinx.coroutines.launch

/** The one-line summary above the transcript (plan Q25). A stale summary is one the approved wording outran. */
@Composable
fun SummaryCard(note: Note) {
    val summary = note.summary ?: return
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("Summary", Modifier.weight(1f))
                if (note.summaryStale) StaleBadge()
            }
            Spacer(Modifier.height(Space.xxs))
            Text(summary, style = MaterialTheme.typography.bodyLarge, color = c.textPrimary)
        }
    }
}

/**
 * The suggestion cards (plan Q25). One card per action: what it is, what it will contain, and the two taps
 * the tier allows - run (prefilled screen or silent alarm) or dismiss. "Re-suggest" re-runs the stage, and
 * "Re-run on remote" forces the remote backend for this note (plan Q3).
 */
@Composable
fun SuggestionSection(note: Note, onChanged: () -> Unit) {
    val c = NoteBuddyTheme.colors
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(note.uid) { mutableStateOf(false) }

    // A card whose recipient is a bare name is resolved through contacts at run time. Without the grant the
    // To field would open empty every time, so ask once, when a note actually has such a card (Q18).
    val contactsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) messenger.show("Contacts permission lets a name fill the To field")
    }
    val wantsContacts = remember(note.suggestions) {
        note.suggestions.any { it.state == ActionState.PENDING && isBareName(it) }
    }
    LaunchedEffect(wantsContacts) {
        if (wantsContacts && ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("Suggested actions", Modifier.weight(1f))
            if (note.actionsStale) StaleBadge()
            QuietButton(
                text = "Re-suggest",
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        services.notes.resuggest(note.uid, false).fold(
                            onSuccess = { messenger.show("Looking for actions again") },
                            onFailure = { messenger.show(it.message ?: "Could not re-suggest") },
                        )
                        busy = false
                        onChanged()
                    }
                },
            )
        }
        Spacer(Modifier.height(Space.xs))
        if (note.suggestions.isEmpty()) {
            Text(
                if (note.status == NoteStatus.SUGGESTING) "Reading the transcript..." else "No actions found in this note yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = c.textSecondary,
            )
            Spacer(Modifier.height(Space.s))
        }
        note.suggestions.forEach { action ->
            SuggestionCard(
                action = action,
                enabled = !busy,
                onRun = {
                    scope.launch {
                        services.actions.run(note.uid, action.id).fold(
                            onSuccess = { onChanged() },
                            onFailure = { messenger.show(it.message ?: "Could not run that action") },
                        )
                    }
                },
                onDismiss = {
                    scope.launch {
                        services.actions.dismiss(note.uid, action.id)
                            .onFailure { messenger.show(it.message ?: "Could not dismiss") }
                        onChanged()
                    }
                },
            )
            Spacer(Modifier.height(Space.s))
        }
        SecondaryButton(
            text = "Re-run on remote",
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Rounded.Refresh,
            onClick = {
                busy = true
                scope.launch {
                    services.notes.resuggest(note.uid, true).fold(
                        onSuccess = { messenger.show("Asked the remote model") },
                        onFailure = { messenger.show(it.message ?: "Remote model failed") },
                    )
                    busy = false
                    onChanged()
                }
            },
        )
    }
}

@Composable
private fun SuggestionCard(
    action: SuggestedAction,
    enabled: Boolean,
    onRun: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = NoteBuddyTheme.colors
    val pending = action.state == ActionState.PENDING
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon(action.type), null, tint = if (pending) c.accent else c.textSecondary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(Space.s))
                Text(
                    title(action),
                    style = MaterialTheme.typography.titleMedium,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (!pending) {
                    Text(
                        action.state.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (action.state == ActionState.FAILED) c.danger else c.textSecondary,
                    )
                }
            }
            detail(action)?.let {
                Spacer(Modifier.height(Space.xxs))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
            }
            // F3: the suggester's date review flag must be visible, not buried in `evidence`. A past or
            // uncertain date shows a warning here so the user reviews the date before tapping Run.
            warning(action)?.let {
                Spacer(Modifier.height(Space.xs))
                Surface(
                    color = c.danger.copy(alpha = 0.14f),
                    shape = RoundedCornerShape(Space.xs),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(horizontal = Space.s, vertical = Space.xs), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.WarningAmber, null, tint = c.danger, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(Space.xs))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = c.danger)
                    }
                }
            }
            if (pending) {
                Spacer(Modifier.height(Space.s))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    PrimaryButton(runLabel(action), onClick = onRun, enabled = enabled, modifier = Modifier.weight(1f), icon = Icons.Rounded.Check)
                    QuietButton("Dismiss", onClick = onDismiss, enabled = enabled, color = c.textSecondary)
                }
            }
        }
    }
}

private fun icon(type: ActionType): ImageVector = when (type) {
    ActionType.CALENDAR_EVENT -> Icons.Rounded.CalendarMonth
    ActionType.EMAIL_DRAFT -> Icons.Rounded.Email
    ActionType.SMS_DRAFT -> Icons.Rounded.Sms
    ActionType.CONTACT -> Icons.Rounded.Person
    ActionType.ALARM_TIMER -> Icons.Rounded.AccessTime
    ActionType.MAPS -> Icons.Rounded.Place
    ActionType.SHARE -> Icons.Rounded.Share
    ActionType.REMINDER -> Icons.Rounded.NotificationsActive
    ActionType.SUMMARIZE -> Icons.AutoMirrored.Rounded.EventNote
}

/** The button wording doubles as the tier explanation: prefilled screen vs silent alarm. */
private fun runLabel(action: SuggestedAction): String = when (action.type) {
    ActionType.CALENDAR_EVENT -> "Add to calendar"
    ActionType.EMAIL_DRAFT -> "Draft email"
    ActionType.SMS_DRAFT -> "Draft SMS"
    ActionType.CONTACT -> "Add contact"
    ActionType.ALARM_TIMER -> "Set alarm"
    ActionType.MAPS -> "Show map"
    ActionType.SHARE -> "Share"
    ActionType.REMINDER -> "Set reminder"
    ActionType.SUMMARIZE -> "Open"
}

private fun title(action: SuggestedAction): String {
    val a = action.arguments
    return when (action.type) {
        ActionType.CALENDAR_EVENT -> a["title"].orEmpty().ifBlank { "Calendar event" }
        ActionType.EMAIL_DRAFT -> "Email draft"
        ActionType.SMS_DRAFT -> "Text message"
        ActionType.CONTACT -> a["name"].orEmpty().ifBlank { "New contact" }
        ActionType.ALARM_TIMER -> "Alarm"
        ActionType.MAPS -> a["query"].orEmpty().ifBlank { "Map" }
        ActionType.SHARE -> "Share text"
        ActionType.REMINDER -> a["title"].orEmpty().ifBlank { "Reminder" }
        ActionType.SUMMARIZE -> "Summary"
    }
}

/** What will be prefilled, shown before the tap so the user knows what the screen will contain. */
private fun detail(action: SuggestedAction): String? {
    val a = action.arguments
    val parts = when (action.type) {
        ActionType.CALENDAR_EVENT -> listOf(eventWhen(a["begin_time"], a["end_time"]) ?: a["begin_time"], a["description"])
        ActionType.EMAIL_DRAFT -> listOf(a["extra_email"], a["extra_subject"], a["extra_text"])
        ActionType.SMS_DRAFT -> listOf(a["phone_number"], a["text"].orEmpty().ifBlank { a["sms_body"].orEmpty() })
        ActionType.CONTACT -> listOf(a["phone_number"], a["email"])
        ActionType.ALARM_TIMER -> listOf(hhmm(a["hour"], a["minutes"]), a["message"])
        ActionType.MAPS -> listOf(a["query"])
        ActionType.SHARE -> listOf(a["text"])
        ActionType.REMINDER -> listOf(eventWhen(a["begin_time"], null) ?: a["begin_time"], a["description"].orEmpty().ifBlank { a["message"].orEmpty() })
        ActionType.SUMMARIZE -> listOf(a["title"])
    }
    return parts.filter { !it.isNullOrBlank() }.joinToString("  ·  ").ifBlank { null }
}

/**
 * The date-review warning the suggester attached, or null when the date is trustworthy. The suggester writes
 * `Review date: ...` into `evidence` (ActionSuggester.flagActionDates); this surfaces that one line on the
 * card so a past or uncertain date is visible before the user taps Run (F3).
 */
internal fun warning(action: SuggestedAction): String? =
    action.evidence
        ?.lineSequence()
        ?.firstOrNull { it.startsWith("Review date:") }
        ?.removePrefix("Review date:")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private fun hhmm(hour: String?, minutes: String?): String? {
    val h = hour?.toIntOrNull() ?: return null
    val m = minutes?.toIntOrNull() ?: 0
    return "%02d:%02d".format(h, m)
}

/**
 * True when the card's recipient is a name that only contacts can turn into an address - the case where the
 * run would otherwise open a compose screen with an empty To field.
 */
private fun isBareName(action: SuggestedAction): Boolean {
    val a = action.arguments
    val raw = when (action.type) {
        ActionType.EMAIL_DRAFT -> a["extra_email"] ?: a["to"] ?: a["recipient"] ?: a["email"]
        ActionType.SMS_DRAFT -> a["phone_number"] ?: a["to"] ?: a["recipient"]
        else -> null
    }.orEmpty()
    return raw.isNotBlank() && !raw.contains('@') && raw.none { it.isDigit() }
}

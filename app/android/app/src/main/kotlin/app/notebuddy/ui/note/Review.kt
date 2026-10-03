package app.notebuddy.ui.note

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.CorrectionDecision
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.TranscriptCorrection
import app.notebuddy.ui.Format
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Space
import app.notebuddy.ui.theme.TranscriptStyle
import app.notebuddy.ui.theme.speaker

/**
 * One speaker turn during review: the original wording struck through beside each highlighted replacement,
 * a per-change accept/reject control, and an explicit edit action. The turn's raw text and audio timings are
 * never rewritten here; only the readable text is rebuilt by the repository.
 */
@Composable
fun TurnReviewBlock(
    turn: TurnWords,
    speaker: Speaker?,
    corrections: List<TranscriptCorrection>,
    approved: Boolean,
    onDecide: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onSeek: (Long) -> Unit,
    onRename: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = NoteBuddyTheme.colors
    val seg = turn.segment
    val color = c.speaker(seg.speakerId)
    val label = speaker?.label ?: "Speaker ${seg.speakerId + 1}"
    var editing by remember(seg) { mutableStateOf(false) }
    var draft by remember(seg) { mutableStateOf("") }
    val requester = remember { FocusRequester() }
    val sorted = remember(corrections) { corrections.sortedBy { it.start } }

    GlassCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = Space.l, end = Space.l, top = Space.s, bottom = Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .semantics { contentDescription = label }
                    .padding(end = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, style = MaterialTheme.typography.titleSmall, color = color)
            }
            Spacer(Modifier.weight(1f))
            if (!approved) {
                GlassIconButton(Icons.Rounded.Edit, "Edit this turn", onClick = {
                    draft = seg.text
                    editing = true
                })
            }
            TextButton(onClick = { onSeek(seg.startMs) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Icon(Icons.Rounded.PlayArrow, null, tint = c.accent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(Format.duration(seg.startMs), style = MaterialTheme.typography.labelMedium.merge(NumericStyle), color = c.accent)
                }
            }
        }

        if (editing) {
            LaunchedEffect(Unit) { requester.requestFocus() }
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = TranscriptStyle.copy(color = c.textPrimary),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (draft.isNotBlank()) { onEdit(draft.trim()); editing = false } }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(requester)
                    .semantics { contentDescription = "Editable transcript turn" }
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.fieldFill)
                    .padding(Space.s),
            )
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                TextButton(onClick = { editing = false }) { Text("Cancel", color = c.textSecondary) }
                TextButton(
                    onClick = { if (draft.isNotBlank()) { onEdit(draft.trim()); editing = false } },
                    enabled = draft.isNotBlank(),
                ) { Text("Save edit", color = c.accent) }
            }
        } else {
            Text(
                reviewAnnotated(seg.rawText ?: seg.text, sorted, approved, c.textSecondary, c.accent),
                style = TranscriptStyle,
                color = c.textPrimary,
            )
        }

        if (!approved && !editing && sorted.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                sorted.forEach { change ->
                    ChangeRow(change, onDecide)
                }
            }
        }
    }
}

/** Small warning chip shown beside a summary/actions header the approved wording has outrun. */
@Composable
fun StaleBadge(modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    Row(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .background(c.warning.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Icon(
            androidx.compose.material.icons.Icons.Rounded.Refresh, null,
            tint = c.warning, modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text("Out of date", style = MaterialTheme.typography.labelSmall, color = c.warning)
    }
}

/** Marker for a title the pipeline inferred and the user never confirmed. */
@Composable
fun ProvisionalBadge(modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    Text(
        "Not confirmed",
        modifier
            .clip(RoundedCornerShape(6.dp))
            .background(c.fieldFill)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = c.textSecondary,
    )
}

@Composable
private fun ChangeRow(change: TranscriptCorrection, onDecide: (String, Boolean) -> Unit) {
    val c = NoteBuddyTheme.colors
    val decided = change.decision != CorrectionDecision.PENDING
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(c.fieldFill.copy(alpha = 0.5f))
            .padding(horizontal = Space.s, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            change.original,
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
            textDecoration = TextDecoration.LineThrough,
        )
        Spacer(Modifier.width(Space.xs))
        androidx.compose.material3.Icon(
            Icons.Rounded.PlayArrow, null, tint = c.textSecondary, modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(Space.xs))
        Text(change.replacement, style = MaterialTheme.typography.bodySmall, color = c.accent)
        Spacer(Modifier.weight(1f))
        if (decided) {
            val accepted = change.decision != CorrectionDecision.REJECTED
            Text(
                when (change.decision) {
                    CorrectionDecision.BULK_ACCEPTED -> "Accepted (all)"
                    CorrectionDecision.ACCEPTED -> "Accepted"
                    CorrectionDecision.MANUAL -> "Edited"
                    else -> "Kept original"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (accepted) c.success else c.textSecondary,
            )
            Spacer(Modifier.width(Space.xs))
        }
        androidx.compose.material3.IconButton(
            onClick = { onDecide(change.id, false) },
            modifier = Modifier.size(32.dp).semantics { contentDescription = "Reject ${change.replacement}" },
        ) {
            androidx.compose.material3.Icon(
                Icons.Rounded.Close, null,
                tint = if (change.decision == CorrectionDecision.REJECTED) c.danger else c.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        androidx.compose.material3.IconButton(
            onClick = { onDecide(change.id, true) },
            modifier = Modifier.size(32.dp).semantics { contentDescription = "Accept ${change.replacement}" },
        ) {
            androidx.compose.material3.Icon(
                Icons.Rounded.Check, null,
                tint = if (change.decision == CorrectionDecision.ACCEPTED || change.decision == CorrectionDecision.BULK_ACCEPTED) c.success else c.textSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Original wording struck through beside the highlighted replacement, in reading order. */
private fun reviewAnnotated(
    raw: String,
    corrections: List<TranscriptCorrection>,
    approved: Boolean,
    struckColor: Color,
    accent: Color,
) = buildAnnotatedString {
    var cursor = 0
    for (change in corrections) {
        if (change.start < cursor || change.end > raw.length || change.start > change.end) continue
        append(raw.substring(cursor, change.start))
        if (change.decision == CorrectionDecision.REJECTED) {
            withStyle(SpanStyle(color = struckColor, textDecoration = TextDecoration.LineThrough)) { append(change.original) }
        } else {
            withStyle(SpanStyle(color = struckColor, textDecoration = TextDecoration.LineThrough)) { append(change.original) }
            append(" ")
            withStyle(SpanStyle(color = accent, background = accent.copy(alpha = 0.14f))) { append(change.replacement) }
        }
        cursor = change.end
    }
    append(raw.substring(cursor.coerceAtMost(raw.length)))
}

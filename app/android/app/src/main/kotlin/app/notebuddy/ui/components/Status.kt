package app.notebuddy.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.ProcessingStage
import app.notebuddy.ui.theme.NoteBuddyColors
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.speaker

/** What a note card shows: the pipeline status. */
enum class DisplayStatus(val label: String, val inProgress: Boolean) {
    ON_DEVICE("On device", false),
    TRANSFERRING("Transferring", true),
    RECORDING("Recording", true),
    QUEUED("Queued", false),
    TRANSCRIBING("Transcribing", true),
    LABELING("Labeling speakers", true),
    SUGGESTING("Summarizing", true),
    READY("Ready", false),
    FAILED("Failed", false),
    NEEDS_REVIEW("Needs review", false),
}

fun Note.displayStatus(): DisplayStatus = when {
    // A corrected transcript the user never approved is the one state that asks for action; it outranks
    // "Ready" but never hides a failure or an in-progress stage.
    status == NoteStatus.READY && needsReview() -> DisplayStatus.NEEDS_REVIEW
    else -> when (status) {
        NoteStatus.ON_DEVICE -> DisplayStatus.ON_DEVICE
        NoteStatus.TRANSFERRING -> DisplayStatus.TRANSFERRING
        NoteStatus.RECORDING -> DisplayStatus.RECORDING
        NoteStatus.QUEUED -> DisplayStatus.QUEUED
        NoteStatus.TRANSCRIBING -> DisplayStatus.TRANSCRIBING
        NoteStatus.DIARIZING -> DisplayStatus.LABELING
        NoteStatus.SUGGESTING -> DisplayStatus.SUGGESTING
        NoteStatus.READY -> DisplayStatus.READY
        NoteStatus.FAILED -> DisplayStatus.FAILED
    }
}

/**
 * Whether a note still needs the user's review: a corrected transcript exists and was never explicitly
 * approved. Opening the note does not change this, and neither does generating corrections.
 */
fun Note.needsReview(): Boolean = transcript?.review?.let { it.corrections.isNotEmpty() && !it.approved } ?: false

fun DisplayStatus.color(c: NoteBuddyColors): Color = when (this) {
    DisplayStatus.ON_DEVICE, DisplayStatus.QUEUED -> c.neutralChip
    DisplayStatus.TRANSFERRING -> c.info
    DisplayStatus.RECORDING -> c.danger
    DisplayStatus.TRANSCRIBING, DisplayStatus.LABELING, DisplayStatus.SUGGESTING -> c.accent
    DisplayStatus.READY -> c.success
    DisplayStatus.FAILED -> c.danger
    DisplayStatus.NEEDS_REVIEW -> c.warning
}

fun ProcessingStage.label(): String = when (this) {
    ProcessingStage.TRANSFER -> "Transferring from device"
    ProcessingStage.TRANSCRIBE -> "Transcribing"
    ProcessingStage.DIARIZE -> "Labeling speakers"
    ProcessingStage.ALIGN -> "Aligning words"
    ProcessingStage.SUGGEST -> "Summarizing and suggesting actions"
}

@Composable
fun StatusChip(status: DisplayStatus, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val color = status.color(c)
    Row(
        modifier
            .clip(CircleShape)
            .background(color.copy(alpha = if (c.isDark) 0.14f else 0.10f))
            .border(1.dp, color.copy(alpha = 0.22f), CircleShape)
            .heightIn(min = 26.dp)
            .padding(horizontal = 10.dp, vertical = 3.dp)
            .clearAndSetSemantics { contentDescription = "Status: ${status.label}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when (status) {
            DisplayStatus.FAILED -> Icon(Icons.Rounded.ErrorOutline, null, tint = color, modifier = Modifier.size(14.dp))
            DisplayStatus.NEEDS_REVIEW -> Icon(Icons.Rounded.RateReview, null, tint = color, modifier = Modifier.size(14.dp))
            else -> StatusDot(color, pulsing = status.inProgress)
        }
        Text(status.label, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
    }
}

@Composable
fun StatusDot(color: Color, pulsing: Boolean, modifier: Modifier = Modifier, size: Int = 7) {
    val alpha = if (pulsing && !NoteBuddyTheme.reduceMotion) {
        val t = rememberInfiniteTransition(label = "dot")
        val a by t.animateFloat(1f, 0.25f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "dot-a")
        a
    } else {
        1f
    }
    Box(
        modifier
            .size(size.dp)
            .graphicsLayer { this.alpha = alpha }
            .clip(CircleShape)
            .background(color),
    )
}

/** Solid speaker badge with the label's initial; always paired with a text label nearby. */
@Composable
fun SpeakerAvatar(speakerId: Int, label: String, modifier: Modifier = Modifier, size: Int = 28) {
    val c = NoteBuddyTheme.colors
    val color = c.speaker(speakerId)
    Box(
        modifier.size(size.dp).clip(CircleShape).background(color).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val default = Regex("^Speaker (\\d+)$").find(label.trim())?.groupValues?.get(1)
        // The badge is decorative (the name is always shown beside it), so its glyph is sized to the
        // circle in dp and does not grow with the font scale, which would overflow the circle.
        val glyph = with(LocalDensity.current) { (size * 0.46f).dp.toSp() }
        Text(
            default ?: label.trim().firstOrNull()?.uppercase() ?: "?",
            style = MaterialTheme.typography.labelLarge.copy(fontSize = glyph, lineHeight = glyph),
            color = if (c.isDark) Color(0xFF10121C) else Color.White,
            textAlign = TextAlign.Center,
        )
    }
}

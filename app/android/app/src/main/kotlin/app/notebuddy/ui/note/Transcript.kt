package app.notebuddy.ui.note

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.SpeakerSegment
import app.notebuddy.domain.Transcript
import app.notebuddy.domain.Word
import app.notebuddy.ui.Format
import app.notebuddy.ui.components.SpeakerAvatar
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Space
import app.notebuddy.ui.theme.TranscriptStyle
import app.notebuddy.ui.theme.speaker

/** A speaker turn with the words that fall inside it, plus the index of its first word overall. */
data class TurnWords(val segment: SpeakerSegment, val words: List<Word>, val firstWord: Int)

fun Transcript.turns(): List<TurnWords> {
    var cursor = 0
    return segments.map { seg ->
        while (cursor < words.size && words[cursor].startMs < seg.startMs) cursor++
        val first = cursor
        while (cursor < words.size && words[cursor].startMs < seg.endMs) cursor++
        TurnWords(seg, words.subList(first, cursor), first)
    }
}

/** Index of the word being spoken at [ms], or -1 before the first word. */
fun List<Word>.indexAt(ms: Long): Int {
    var lo = 0
    var hi = size - 1
    var ans = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].startMs <= ms) {
            ans = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return ans
}

/**
 * One speaker turn. [activeWord] is the global index of the word under the playhead, or null
 * when playback has not started (all text then reads at full strength).
 */
@Composable
fun TurnBlock(
    turn: TurnWords,
    speaker: Speaker?,
    activeWord: Int?,
    onSeek: (Long) -> Unit,
    onRename: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = NoteBuddyTheme.colors
    val seg = turn.segment
    val color = c.speaker(seg.speakerId)
    val label = speaker?.label ?: "Speaker ${seg.speakerId + 1}"
    val seek by rememberUpdatedState(onSeek)
    var showOriginal by remember(seg) { mutableStateOf(false) }
    val hasCorrection = seg.rawText != null && seg.rawText != seg.text
    val showingCorrection = hasCorrection && !showOriginal
    val localActive = if (showingCorrection) null else activeWord?.let { it - turn.firstWord }?.takeIf { it in turn.words.indices }

    val ranges = remember(turn, showingCorrection) {
        var pos = 0
        if (showingCorrection) emptyList() else turn.words.map { w ->
            val r = pos until pos + w.text.length
            pos += w.text.length + 1
            r
        }
    }
    val text: AnnotatedString = if (showingCorrection || turn.words.isEmpty()) {
        AnnotatedString(if (showOriginal) seg.rawText ?: seg.text else seg.text)
    } else {
        buildAnnotatedString {
            turn.words.forEachIndexed { i, w ->
                val spoken = when {
                    activeWord == null -> true
                    else -> turn.firstWord + i <= activeWord
                }
                withStyle(SpanStyle(color = if (spoken) c.textPrimary else c.textSecondary)) { append(w.text) }
                if (i != turn.words.lastIndex) append(' ')
            }
        }
    }

    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val target: Rect? = remember(layout, localActive) {
        val l = layout ?: return@remember null
        val i = localActive ?: return@remember null
        val r = ranges[i]
        if (r.isEmpty() || r.last >= l.layoutInput.text.length) return@remember null
        l.getBoundingBox(r.first).let { a -> val b = l.getBoundingBox(r.last); if (a.top == b.top) Rect(a.left, a.top, b.right, b.bottom) else a }
    }
    val highlight = remember { Animatable(Rect.Zero, Rect.VectorConverter) }
    val reduce = NoteBuddyTheme.reduceMotion
    LaunchedEffect(target) {
        val t = target ?: return@LaunchedEffect
        if (highlight.value == Rect.Zero || reduce) highlight.snapTo(t) else highlight.animateTo(t, spring(dampingRatio = 0.9f, stiffness = 900f))
    }

    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                customActions = listOf(CustomAccessibilityAction("Play from here") { seek(seg.startMs); true })
            },
        contentPadding = PaddingValues(start = Space.l, end = Space.l, top = Space.s, bottom = Space.l),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "Rename $label", onClick = onRename)
                    .heightIn(min = 48.dp)
                    .padding(end = Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpeakerAvatar(seg.speakerId, label, size = 24)
                Spacer(Modifier.width(Space.xs))
                Text(label, style = MaterialTheme.typography.titleSmall, color = color)
            }
            Spacer(Modifier.weight(1f))
            Text(
                Format.duration(seg.startMs),
                style = MaterialTheme.typography.labelMedium.merge(NumericStyle),
                color = c.textSecondary,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "Play from ${Format.duration(seg.startMs)}") { seek(seg.startMs) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = Space.xs, vertical = 15.dp),
            )
        }
        if (hasCorrection) {
            TextButton(onClick = { showOriginal = !showOriginal }) {
                Text(if (showOriginal) "Show corrected text" else "Show original ASR and word timing")
            }
        }
        Text(
            text,
            style = TranscriptStyle,
            color = c.textPrimary,
            onTextLayout = { layout = it },
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    if (target != null && highlight.value != Rect.Zero) {
                        val r = highlight.value
                        val padH = 4.dp.toPx()
                        val padV = 1.dp.toPx()
                        drawRoundRect(
                            color = color.copy(alpha = if (c.isDark) 0.30f else 0.20f),
                            topLeft = Offset(r.left - padH, r.top - padV),
                            size = Size(r.width + padH * 2, r.height + padV * 2),
                            cornerRadius = CornerRadius(8.dp.toPx()),
                        )
                    }
                }
                .pointerInput(turn, showingCorrection) {
                    detectTapGestures { pos ->
                        val l = layout ?: return@detectTapGestures
                        val off = l.getOffsetForPosition(pos)
                        val i = ranges.indexOfFirst { off >= it.first && off <= it.last + 1 }
                        if (i >= 0) seek(turn.words[i].startMs) else seek(seg.startMs)
                    }
                },
        )
    }
}

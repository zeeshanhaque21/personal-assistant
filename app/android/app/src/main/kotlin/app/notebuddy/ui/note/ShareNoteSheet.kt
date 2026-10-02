package app.notebuddy.ui.note

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.notebuddy.core.store.NoteShareExport
import app.notebuddy.core.store.NoteSharePlan
import app.notebuddy.core.store.NoteSharePlanner
import app.notebuddy.core.store.ShareContext
import app.notebuddy.core.store.ShareMode
import app.notebuddy.domain.Note
import app.notebuddy.share.NoteShareManager
import app.notebuddy.share.ShareFailure
import app.notebuddy.ui.components.ActionRow
import app.notebuddy.ui.components.Messenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.displayTitle
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Share-note sheet: offers the combined audio + complete transcript share, an explicit ZIP
 * compatibility fallback, and an explicit audio-only option when no transcript exists.
 *
 * Approved decisions enforced here (plan section 9):
 * - Playable audio + complete UTF-8 transcript through the system share sheet.
 * - Never silently omit an attachment; a note without a transcript is not shown as complete.
 * - Unreviewed notes require an explicit warning confirmation before the chooser opens.
 * - ZIP compatibility fallback is user-selectable, never automatic.
 */
@Composable
fun ShareNoteSheet(
    note: Note,
    sheets: SheetController,
    context: ShareContext? = null,
) {
    val appContext = LocalContext.current
    val messenger = app.notebuddy.ui.components.LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors

    val hasTranscript = NoteShareExport.hasCompleteTranscript(note)
    val unreviewed = NoteShareExport.isUnreviewed(note)
    var confirmUnreviewed by remember { mutableStateOf(false) }
    var includeAppendix by remember { mutableStateOf(false) }

    SheetTitle(note.displayTitle())

    if (!hasTranscript) {
        Text(
            "This note has no complete transcript yet, so a full share is not ready. " +
                "You can share the audio alone now, or wait for processing to finish.",
            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.m))
    }

    if (unreviewed && hasTranscript) {
        Text(
            "This transcript has not been reviewed for accuracy. The shared document will be labelled Unreviewed.",
            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
            color = c.warning,
        )
        Spacer(Modifier.height(Space.m))
    }

    if (hasTranscript) {
        ActionRow(
            Icons.Rounded.IosShare,
            "Share audio and transcript",
            subtitle = "Playable audio plus the complete text file",
            showChevron = false,
            onClick = {
                if (unreviewed && !confirmUnreviewed) {
                    confirmUnreviewed = true
                    return@ActionRow
                }
                sheets.hide()
                launchShare(appContext, note, context, ShareMode.AUDIO_AND_TRANSCRIPT, includeAppendix, scope, messenger)
            },
        )
    }

    if (hasTranscript) {
        ActionRow(
            Icons.Rounded.Archive,
            "Share as a ZIP (compatibility)",
            subtitle = "Use if an app shows only one of the two files",
            showChevron = false,
            onClick = {
                if (unreviewed && !confirmUnreviewed) {
                    confirmUnreviewed = true
                    return@ActionRow
                }
                sheets.hide()
                launchShare(appContext, note, context, ShareMode.ZIP_FALLBACK, includeAppendix, scope, messenger)
            },
        )
    }

    if (!hasTranscript) {
        ActionRow(
            Icons.Rounded.GraphicEq,
            "Share audio only",
            subtitle = "No transcript will be included",
            showChevron = false,
            onClick = {
                sheets.hide()
                launchShare(appContext, note, context, ShareMode.AUDIO_ONLY, includeAppendix, scope, messenger)
            },
        )
    }

    if (hasTranscript) {
        ActionRow(
            Icons.Rounded.Description,
            if (includeAppendix) "Original and corrections: on" else "Original and corrections: off",
            subtitle = "Include the raw ASR and applied corrections in the text file",
            showChevron = false,
            onClick = { includeAppendix = !includeAppendix },
        )
    }

    if (confirmUnreviewed) {
        Spacer(Modifier.height(Space.l))
        Text(
            "Share this unreviewed transcript anyway? The document will say Unreviewed.",
            style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
            color = c.textPrimary,
        )
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            SecondaryButton("Cancel", onClick = { confirmUnreviewed = false }, modifier = Modifier.weight(1f))
            PrimaryButton("Share unreviewed", onClick = {
                confirmUnreviewed = false
                sheets.hide()
                val mode = if (hasTranscript) ShareMode.AUDIO_AND_TRANSCRIPT else ShareMode.AUDIO_ONLY
                launchShare(appContext, note, context, mode, includeAppendix, scope, messenger)
            }, modifier = Modifier.weight(1f))
        }
    }
}

/**
 * Plans and stages the share off the UI thread, then opens the chooser.
 *
 * Export staging happens on Dispatchers.IO (copying a WAV is not a UI-thread operation). Old exports
 * are pruned before each new share; pruning keeps recent directories so a delivery in flight is safe.
 */
private fun launchShare(
    context: Context,
    note: Note,
    shareContext: ShareContext?,
    mode: ShareMode,
    includeAppendix: Boolean,
    scope: CoroutineScope,
    messenger: Messenger,
) {
    scope.launch {
        val manager = NoteShareManager(context)
        val audioPath = note.audioPath
        val audioFile = audioPath?.let { File(it) }
        val plan: NoteSharePlan = withContext(Dispatchers.IO) {
            NoteSharePlanner.plan(
                note = note,
                context = shareContext,
                mode = mode,
                includeCorrectionsAppendix = includeAppendix,
                audioExists = audioFile?.isFile == true,
                audioSizeBytes = audioFile?.length() ?: 0L,
                availableBytes = manager.exportsRoot.usableSpace,
                allowAudioOnly = mode == ShareMode.AUDIO_ONLY,
            )
        }
        plan.blockedReason?.let { messenger.show(it); return@launch }

        try {
            val prepared = manager.stage(plan)
            withContext(Dispatchers.IO) { manager.pruneOldExports() }
            val send = manager.buildSendIntent(prepared)
            val label = when (plan.mode) {
                ShareMode.AUDIO_AND_TRANSCRIPT -> "Share note"
                ShareMode.ZIP_FALLBACK -> "Share note (ZIP)"
                ShareMode.AUDIO_ONLY -> "Share audio"
            }
            context.startActivity(Intent.createChooser(send, label))
        } catch (e: ShareFailure) {
            messenger.show(e.message ?: "Could not prepare this share")
        } catch (e: Exception) {
            messenger.show("Could not prepare this share")
        }
    }
}

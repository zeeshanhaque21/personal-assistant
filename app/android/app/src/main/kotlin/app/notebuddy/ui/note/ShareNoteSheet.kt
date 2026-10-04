package app.notebuddy.ui.note

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.Messenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.displayTitle
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Share-note sheet: offers the combined audio + complete transcript share, an explicit ZIP
 * compatibility fallback, and an explicit audio-only option when no complete transcript exists.
 *
 * Approved decisions enforced here (plan section 9):
 * - Playable audio + complete UTF-8 transcript through the system share sheet.
 * - Never silently omit an attachment; a note without a stable complete transcript is not shown as complete.
 * - Unreviewed notes require an explicit warning confirmation before the chooser opens, and the confirmation
 *   preserves the exact mode the user chose (see [ShareSheetState]).
 * - The share entry is reachable whenever stable audio exists, so explicit audio-only is possible.
 * - ZIP compatibility fallback is user-selectable, never automatic.
 */
@Composable
fun ShareNoteSheet(
    note: Note,
    sheets: SheetController,
    context: ShareContext? = NoteShareExport.recordingContextOf(note),
) {
    val appContext = LocalContext.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors

    // Derived fresh on every recomposition; if the note changes (review/status), these flip.
    val hasStableAudio = NoteShareExport.hasStableAudio(note)
    val hasTranscript = NoteShareExport.hasCompleteTranscript(note)
    val unreviewed = NoteShareExport.isUnreviewed(note)

    var includeAppendix by remember(note.uid) { mutableStateOf(false) }
    // The exact mode awaiting unreviewed confirmation. Sticky only within one request.
    var pendingMode by remember(note.uid) { mutableStateOf<ShareMode?>(null) }
    var sharing by remember(note.uid) { mutableStateOf(false) }

    // A confirmation must never survive losing the audio/transcript it was about. resolvePending is the
    // tested, shipped guard (not a parallel state machine).
    val resolvedPending = ShareSheetState.resolvePending(pendingMode, hasStableAudio, hasTranscript)
    if (resolvedPending != pendingMode) pendingMode = resolvedPending

    fun launch(mode: ShareMode) {
        if (sharing) return
        sharing = true
        var launched = false
        launchShare(appContext, note, context, mode, includeAppendix, scope, messenger) {
            launched = true
            sheets.hide()
        }.invokeOnCompletion {
            if (!launched) sharing = false
        }
    }

    /** Route a share request through the pure state machine: confirm first when unreviewed. */
    fun request(mode: ShareMode) {
        if (sharing) return
        val result = ShareSheetState.request(mode, isUnreviewed = unreviewed, hasTranscript = hasTranscript, hasStableAudio = hasStableAudio)
        when (result) {
            is ShareSheetState.Result.Launch -> launch(result.mode)
            is ShareSheetState.Result.ConfirmUnreviewed -> pendingMode = result.mode
            null -> messenger.show("That share is not available for this note.")
        }
    }

    SheetTitle(note.displayTitle())
    if (sharing) {
        Text("Preparing share…", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        Spacer(Modifier.height(Space.s))
    }

    if (!hasStableAudio) {
        Text(
            "This note has no audio to share yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.m))
    } else if (!hasTranscript) {
        Text(
            "This note has no complete transcript yet, so a full share is not ready. " +
                "You can share the audio alone now, or wait for processing to finish.",
            style = MaterialTheme.typography.bodyMedium,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.m))
    }

    if (unreviewed && hasTranscript) {
        Text(
            "This transcript has not been reviewed for accuracy. The shared document will be labelled Unreviewed.",
            style = MaterialTheme.typography.bodyMedium,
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
            onClick = { request(ShareMode.AUDIO_AND_TRANSCRIPT) },
        )
        ActionRow(
            Icons.Rounded.Archive,
            "Share as a ZIP (compatibility)",
            subtitle = "Use if an app shows only one of the two files",
            showChevron = false,
            onClick = { request(ShareMode.ZIP_FALLBACK) },
        )
    }

    if (hasStableAudio && !hasTranscript) {
        ActionRow(
            Icons.Rounded.GraphicEq,
            "Share audio only",
            subtitle = "No transcript will be included",
            showChevron = false,
            onClick = { request(ShareMode.AUDIO_ONLY) },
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

    val mode = pendingMode
    if (mode != null) {
        Spacer(Modifier.height(Space.l))
        Text(
            "Share this unreviewed transcript anyway? The document will say Unreviewed.",
            style = MaterialTheme.typography.titleSmall,
            color = c.textPrimary,
        )
        Spacer(Modifier.height(Space.s))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            SecondaryButton("Cancel", onClick = { pendingMode = null }, modifier = Modifier.weight(1f))
            PrimaryButton("Share unreviewed", onClick = {
                val chosen = pendingMode
                pendingMode = null
                if (chosen != null) launch(chosen)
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
    onLaunched: () -> Unit,
): Job {
    return launchPreparedShare(scope, onLaunched) {
        val manager = NoteShareManager(context)
        try {
            val plan: NoteSharePlan = withContext(Dispatchers.IO) {
                // Real file validation, off the UI thread: a vanished/temp/truncated file fails closed here.
                val audio = NoteShareExport.validateAudioFile(note.audioPath)
                NoteSharePlanner.plan(
                    note = note,
                    context = shareContext,
                    mode = mode,
                    includeCorrectionsAppendix = includeAppendix,
                    audioExists = audio is NoteShareExport.AudioValidation.Usable,
                    audioSizeBytes = (audio as? NoteShareExport.AudioValidation.Usable)?.sizeBytes ?: 0L,
                    availableBytes = manager.exportsRoot.usableSpace,
                    allowAudioOnly = mode == ShareMode.AUDIO_ONLY,
                )
            }
            plan.blockedReason?.let { messenger.show(it); return@launchPreparedShare false }

            // ShareFileStager re-validates before copying, closing the check-to-copy race.
            val prepared = manager.stage(plan)
            withContext(Dispatchers.IO) { manager.pruneOldExports() }
            val send = manager.buildSendIntent(prepared)
            val label = when (plan.mode) {
                ShareMode.AUDIO_AND_TRANSCRIPT -> "Share note"
                ShareMode.ZIP_FALLBACK -> "Share note (ZIP)"
                ShareMode.AUDIO_ONLY -> "Share audio"
            }
            context.startActivity(Intent.createChooser(send, label))
            true
        } catch (e: ShareFailure) {
            messenger.show(e.message ?: "Could not prepare this share")
            false
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            messenger.show("Could not prepare this share")
            false
        }
    }
}

/** Dismissing the sheet cancels its scope, so dismiss only after staging and launching the chooser. */
internal fun launchPreparedShare(
    scope: CoroutineScope,
    onLaunched: () -> Unit,
    prepareAndLaunch: suspend () -> Boolean,
) = scope.launch {
    if (prepareAndLaunch()) onLaunched()
}

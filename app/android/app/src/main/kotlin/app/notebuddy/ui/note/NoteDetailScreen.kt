package app.notebuddy.ui.note

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColor
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PersonSearch
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.ProcessingProgress
import app.notebuddy.domain.Speaker
import app.notebuddy.domain.needsIdentification
import app.notebuddy.ui.Format
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.device.rememberDeviceSync
import app.notebuddy.ui.components.NoteBuddyProgressBar
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.GlassTextField
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.LocalSheets
import app.notebuddy.ui.components.MessageState
import app.notebuddy.ui.components.Pill
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.components.SpeakerAvatar
import app.notebuddy.ui.components.StatusChip
import app.notebuddy.ui.components.displayStatus
import app.notebuddy.ui.components.label
import app.notebuddy.ui.displayTitle
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.glass.frostedBlur
import app.notebuddy.ui.nav.LocalNavAnimatedScope
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.nav.Route
import app.notebuddy.ui.nav.sharedNoteBounds
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Radius
import app.notebuddy.ui.theme.Space
import app.notebuddy.ui.theme.speaker
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.math.roundToInt

private sealed interface DetailRow {
    val key: String

    data object Header : DetailRow { override val key = "header" }
    data object Status : DetailRow { override val key = "status" }
    data object ReviewBanner : DetailRow { override val key = "review-banner" }
    data object Summary : DetailRow { override val key = "summary" }
    data object EnrichmentWarning : DetailRow { override val key = "enrichment-warning" }
    data object Identity : DetailRow { override val key = "identity" }
    data object TranscriptLabel : DetailRow { override val key = "t-label" }
    data class Turn(val index: Int) : DetailRow { override val key = "turn-$index" }
    data object Suggestions : DetailRow { override val key = "suggestions" }
    data object Context : DetailRow { override val key = "context" }
    data object Details : DetailRow { override val key = "details" }
}

@Composable
fun NoteDetailScreen(uid: String) {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val initial = remember(uid) { services.notes.notes.value.firstOrNull { it.uid == uid } }
    val noteFlow = remember(uid) { services.notes.note(uid) }
    val note by noteFlow.collectAsStateWithLifecycle(initialValue = initial)
    val active by services.processing.active.collectAsStateWithLifecycle()

    val anim = LocalNavAnimatedScope.current
    val c = NoteBuddyTheme.colors
    val containerFill = anim?.transition?.animateColor(label = "container") { state ->
        if (state == EnterExitState.Visible) Color.Transparent else c.glassFill
    }?.value ?: Color.Transparent

    Box(
        Modifier
            .fillMaxSize()
            .sharedNoteBounds(uid, RoundedCornerShape(Radius.l))
            .background(containerFill),
    ) {
        val n = note
        if (n == null) {
            Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.Center) {
                MessageState(
                    icon = Icons.Rounded.SearchOff,
                    title = "This note is gone",
                    body = "It may have been deleted. Your other notes are safe.",
                ) {
                    PrimaryButton("Back to notes", onClick = { nav.pop() })
                }
            }
        } else {
            NoteContent(n, active?.takeIf { it.noteUid == uid })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteContent(note: Note, progress: ProcessingProgress?) {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val sheets = LocalSheets.current
    val messenger = LocalMessenger.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val syncDevice = rememberDeviceSync(onResult = { result ->
        result.fold(
            onSuccess = { messenger.show(if (it == 0) "Nothing new on the device" else "Transferring $it note${if (it == 1) "" else "s"}") },
            onFailure = { messenger.show(it.message ?: "Could not reach the device") },
        )
    })
    val c = NoteBuddyTheme.colors
    val density = LocalDensity.current
    val haze = LocalHazeState.current

    val transcript = note.transcript
    val turns = remember(transcript) { transcript?.turns().orEmpty() }
    val player = rememberPlayer(note.audioPath, note.durationMs)
    val activeWord: Int? = if (transcript != null && (player.playing || player.positionMs > 0)) {
        transcript.words.indexAt(player.positionMs).takeIf { it >= 0 }
    } else {
        null
    }

    val rows = remember(note.status, turns.size, note.summary, note.suggestions, note.enrichmentError, note.transcript?.review, transcript?.speakers, note.recordingContext) {
        buildList {
            add(DetailRow.Header)
            if (note.status != NoteStatus.READY) add(DetailRow.Status)
            if (note.transcript?.review != null) add(DetailRow.ReviewBanner)
            if (note.summary != null) add(DetailRow.Summary)
            if (note.enrichmentError != null) add(DetailRow.EnrichmentWarning)
            if (transcript?.speakers?.any { it.needsIdentification } == true) add(DetailRow.Identity)
            if (turns.isNotEmpty()) {
                add(DetailRow.TranscriptLabel)
                turns.indices.forEach { add(DetailRow.Turn(it)) }
            }
            if (note.transcript != null) add(DetailRow.Suggestions)
            if (note.recordingContext != null) add(DetailRow.Context)
            add(DetailRow.Details)
        }
    }

    val listState = rememberLazyListState()
    var topBarPx by remember { mutableIntStateOf(0) }
    var playerPx by remember { mutableIntStateOf(0) }
    val topDp = with(density) { topBarPx.toDp() }
    val bottomDp = with(density) { playerPx.toDp() }

    // Follow along: keep the turn being spoken in view while playing.
    val activeTurn = activeWord?.let { w -> turns.indexOfLast { it.firstWord <= w } }
    LaunchedEffect(listState, rows) {
        snapshotFlow { if (player.playing) activeTurn else null }
            .distinctUntilChanged()
            .collect { t ->
                if (t == null) return@collect
                val index = rows.indexOfFirst { it is DetailRow.Turn && it.index == t }
                if (index < 0) return@collect
                val info = listState.layoutInfo
                val item = info.visibleItemsInfo.firstOrNull { it.index == index }
                val visibleTop = topBarPx
                val visibleBottom = info.viewportEndOffset - playerPx
                val fullyVisible = item != null && item.offset >= visibleTop && item.offset + item.size <= visibleBottom
                if (!fullyVisible) listState.animateScrollToItem(index, -topBarPx - with(density) { Space.s.roundToPx() })
            }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().hazeSource(haze, zIndex = HazeLayer.CONTENT),
            contentPadding = PaddingValues(
                start = Space.gutter,
                end = Space.gutter,
                top = topDp + Space.s,
                bottom = bottomDp + Space.xl + if (note.audioPath == null) WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() else 0.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            itemsIndexed(rows, key = { _, r -> r.key }) { _, row ->
                when (row) {
                    DetailRow.Header -> NoteHeader(note, sheets)
                    DetailRow.Status -> StatusCard(note, progress, onRetry = {
                        scope.launch {
                            services.notes.reprocess(note.uid).fold(
                                onSuccess = { messenger.show("Queued for processing") },
                                onFailure = { messenger.show(it.message ?: "Could not reprocess") },
                            )
                        }
                    }, onSyncDevice = syncDevice)
                    DetailRow.TranscriptLabel -> SectionLabel("Transcript", Modifier.padding(top = Space.s, start = Space.xxs))
                    DetailRow.Summary -> SummaryCard(note)
                    DetailRow.EnrichmentWarning -> Text(
                        "${note.enrichmentError}. Your original transcript is preserved. Use Re-suggest to retry.",
                        color = c.textSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    DetailRow.ReviewBanner -> ReviewBanner(note, scope, services, messenger)
                    DetailRow.Identity -> IdentityCard(note, sheets)
                    DetailRow.Suggestions -> SuggestionSection(note, onChanged = {})
                    is DetailRow.Turn -> {
                        val turn = turns[row.index]
                        val speaker = transcript?.speakers?.firstOrNull { it.id == turn.segment.speakerId }
                        val review = transcript?.review
                        if (review != null) {
                            val segmentCorrections = review.corrections.filter { it.segment == row.index }
                            TurnReviewBlock(
                                turn = turn,
                                speaker = speaker,
                                corrections = segmentCorrections,
                                approved = review.approved,
                                onDecide = { id, accept ->
                                    scope.launch {
                                        services.notes.reviewCorrection(note.uid, id, accept).onFailure {
                                            messenger.show(it.message ?: "Could not save that decision")
                                        }
                                    }
                                },
                                onEdit = { text ->
                                    scope.launch {
                                        services.notes.editTranscriptTurn(note.uid, row.index, text).onFailure {
                                            messenger.show(it.message ?: "Could not save the edit")
                                        }
                                    }
                                },
                                onSeek = { ms ->
                                    player.seekTo(ms)
                                    if (!player.playing && player.ready) player.toggle()
                                },
                                onRename = { sheets.show { IdentifySpeakerSheet(note, speaker ?: Speaker(turn.segment.speakerId, "Speaker ${turn.segment.speakerId + 1}"), sheets) } },
                            )
                        } else {
                            TurnBlock(
                                turn = turn,
                                speaker = speaker,
                                activeWord = activeWord,
                                onSeek = { ms ->
                                    player.seekTo(ms)
                                    if (!player.playing && player.ready) player.toggle()
                                },
                                onRename = { sheets.show { IdentifySpeakerSheet(note, speaker ?: Speaker(turn.segment.speakerId, "Speaker ${turn.segment.speakerId + 1}"), sheets) } },
                            )
                        }
                    }
                    DetailRow.Context -> ContextCard(note)
                    DetailRow.Details -> DetailsFooter(note, onDelete = { sheets.show { DeleteSheet(note, sheets) } })
                }
            }
        }

        val scrolled by remember { androidx.compose.runtime.derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 120 } }
        GlassTopBar(
            modifier = Modifier.onSizeChanged { topBarPx = it.height },
            navigation = { GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onClick = { nav.pop() }) },
            title = {
                AnimatedVisibility(scrolled, enter = fadeIn(), exit = fadeOut()) {
                    Text(note.displayTitle(), style = MaterialTheme.typography.titleMedium, color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            },
            actions = {
                if (app.notebuddy.core.store.NoteShareExport.hasStableAudio(note)) GlassIconButton(Icons.Rounded.IosShare, "Share note", onClick = { sheets.show { ShareNoteSheet(note, sheets) } })
                GlassIconButton(Icons.Rounded.MoreHoriz, "More actions", onClick = { sheets.show { MoreSheet(note, sheets) } })
            },
        )

        if (note.audioPath != null) {
            PlayerBar(
                player = player,
                note = note,
                modifier = Modifier.align(Alignment.BottomCenter).onSizeChanged { playerPx = it.height },
            )
        } else {
            LaunchedEffect(Unit) { playerPx = 0 }
        }
    }
}

private fun shareMarkdown(
    note: Note,
    services: app.notebuddy.domain.NoteBuddyServices,
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
    messenger: app.notebuddy.ui.components.Messenger,
) {
    scope.launch {
        services.notes.exportMarkdown(note.uid).fold(
            onSuccess = { md ->
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, note.displayTitle())
                    .putExtra(Intent.EXTRA_TEXT, md)
                context.startActivity(Intent.createChooser(send, "Share note as Markdown"))
            },
            onFailure = { messenger.show(it.message ?: "Could not export this note") },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteHeader(note: Note, sheets: SheetController) {
    val c = NoteBuddyTheme.colors
    val services = LocalServices.current
    val scope = rememberCoroutineScope()
    val messenger = LocalMessenger.current
    val focus = LocalFocusManager.current
    var editing by rememberSaveable(note.uid) { mutableStateOf(false) }
    var draft by rememberSaveable(note.uid) { mutableStateOf("") }
    val requester = remember { FocusRequester() }

    fun save() {
        val value = draft.trim().ifEmpty { null }
        editing = false
        focus.clearFocus()
        if (value != note.title) scope.launch {
            services.notes.setTitle(note.uid, value).onFailure { messenger.show(it.message ?: "Could not rename") }
        }
    }

    Column(Modifier.fillMaxWidth().padding(top = Space.xs, bottom = Space.xs)) {
        Text(
            "${Format.fullDate(note.createdAt)}  ·  ${Format.duration(note.durationMs)}",
            style = MaterialTheme.typography.labelLarge.merge(NumericStyle),
            color = c.textSecondary,
            modifier = Modifier.padding(start = Space.xxs),
        )
        Spacer(Modifier.height(Space.xs))
        if (editing) {
            LaunchedEffect(Unit) { requester.requestFocus() }
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    textStyle = MaterialTheme.typography.headlineSmall.copy(color = c.textPrimary),
                    cursorBrush = SolidColor(c.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(requester)
                        .semantics { contentDescription = "Note title" }
                        .clip(RoundedCornerShape(Radius.s))
                        .background(c.fieldFill)
                        .border(1.5.dp, c.accent, RoundedCornerShape(Radius.s))
                        .padding(horizontal = Space.s, vertical = Space.xs),
                    decorationBox = { inner ->
                        Box {
                            if (draft.isEmpty()) Text("Automatic title", style = MaterialTheme.typography.headlineSmall, color = c.textSecondary)
                            inner()
                        }
                    },
                )
                Spacer(Modifier.width(Space.xs))
                GlassIconButton(Icons.Rounded.Check, "Save title", onClick = { save() }, tint = c.accent)
            }
            Text(
                "Leave empty to use the first words of the transcript.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
                modifier = Modifier.padding(start = Space.xxs, top = Space.xxs),
            )
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.s))
                    .clickable(role = Role.Button, onClickLabel = "Edit title") {
                        draft = note.title.orEmpty()
                        editing = true
                    }
                    .padding(start = Space.xxs, top = Space.xxs, bottom = Space.xxs),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    note.displayTitle(),
                    style = MaterialTheme.typography.headlineSmall,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                if (note.titleProvisional) {
                    Spacer(Modifier.width(Space.xs))
                    ProvisionalBadge()
                }
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, tint = c.textSecondary, modifier = Modifier.size(20.dp))
                }
            }
        }
        Spacer(Modifier.height(Space.s))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip(note.displayStatus())
            note.transcript?.speakers?.forEach { s ->
                Pill(
                    text = s.label,
                    selected = false,
                    onClick = { sheets.show { IdentifySpeakerSheet(note, s, sheets) } },
                    leading = { SpeakerAvatar(s.id, s.label, size = 20) },
                    asToggle = false,
                    a11yLabel = speakerPillLabel(s),
                )
            }
        }
        note.transcript?.speakers?.firstOrNull { it.needsIdentification }?.let { s ->
            Spacer(Modifier.height(Space.xs))
            Text(
                identityNote(s) ?: "Tap a speaker to name their voice.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
                modifier = Modifier.padding(start = Space.xxs),
            )
        }
        Spacer(Modifier.height(Space.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            note.tags.forEach { tag ->
                Pill(
                    text = "#$tag",
                    selected = false,
                    onClick = {
                        scope.launch { services.notes.setTags(note.uid, note.tags - tag) }
                        messenger.show("Removed #$tag")
                    },
                    trailing = { Icon(Icons.Rounded.Close, null, tint = c.textSecondary, modifier = Modifier.size(16.dp)) },
                    asToggle = false,
                    a11yLabel = "Tag $tag. Remove",
                )
            }
            Pill(
                text = if (note.tags.isEmpty()) "Add tag" else "Tag",
                selected = false,
                onClick = { sheets.show { TagSheet(note, sheets) } },
                leading = { Icon(Icons.Rounded.Add, null, tint = c.accent, modifier = Modifier.size(18.dp)) },
                asToggle = false,
                    a11yLabel = "Add tag",
            )
        }
    }
}

@Composable
private fun StatusCard(note: Note, progress: ProcessingProgress?, onRetry: () -> Unit, onSyncDevice: () -> Unit) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        when (note.status) {
            NoteStatus.FAILED -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ErrorOutline, null, tint = c.danger, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(Space.s))
                    Text("Processing failed", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                }
                Spacer(Modifier.height(Space.xs))
                Text(note.error ?: "Something went wrong while processing this note.", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
                Spacer(Modifier.height(Space.l))
                PrimaryButton("Try again", onClick = onRetry, icon = Icons.Rounded.Refresh, modifier = Modifier.fillMaxWidth())
                if (note.audioPath != null) {
                    Spacer(Modifier.height(Space.xs))
                    Text("The recording is safe; you can still play it below.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
                }
            }
            NoteStatus.ON_DEVICE -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SettingsInputAntenna, null, tint = c.info, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(Space.s))
                    Text("Still on your Note Buddy", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                }
                Spacer(Modifier.height(Space.xs))
                Text("It moves to this phone over Wi-Fi on the next sync, then gets transcribed here.", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
                Spacer(Modifier.height(Space.l))
                SecondaryButton("Sync now", onClick = onSyncDevice, modifier = Modifier.fillMaxWidth())
            }
            else -> {
                val stage = progress?.stage?.label() ?: when (note.status) {
                    NoteStatus.TRANSFERRING -> "Transferring from device"
                    NoteStatus.QUEUED -> "Waiting to be transcribed"
                    NoteStatus.DIARIZING -> "Labeling speakers"
                    else -> "Transcribing"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (note.status == NoteStatus.QUEUED) {
                        Icon(Icons.Rounded.HourglassTop, null, tint = c.textSecondary, modifier = Modifier.size(22.dp))
                    } else {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.accent)
                    }
                    Spacer(Modifier.width(Space.s))
                    Text(stage, style = MaterialTheme.typography.titleMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
                    progress?.fraction?.let {
                        Text("${(it * 100).toInt()}%", style = MaterialTheme.typography.labelLarge.merge(NumericStyle), color = c.textSecondary)
                    }
                }
                Spacer(Modifier.height(Space.s))
                NoteBuddyProgressBar(if (note.status == NoteStatus.QUEUED) 0f else progress?.fraction)
                Spacer(Modifier.height(Space.s))
                Text(
                    "Everything runs on this phone. The transcript appears here when it is ready; you can leave this screen.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary,
                )
            }
        }
    }
}

/**
 * Where and when this note was recorded, when the phone captured a context at start. The address is always an
 * approximation, and an old fix is labelled as old rather than shown as a current position.
 */
@Composable
private fun ContextCard(note: Note) {
    val ctx = note.recordingContext ?: return
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Place, null, tint = c.accent, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Space.s))
            Text("Recorded here", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
        }
        val approximate = ctx.approximate
        // Freshness is judged against the recording-start anchor, not the clock at the moment of viewing: a fix
        // that was already old when the note was recorded stays "old", it does not become current because the
        // user opens the note soon afterwards (Gate C4). A note with no start/sync time to judge the fix against
        // (only a location survived) is shown as UNCERTAIN rather than guessed either way.
        val stale = ctx.isStale()
        val ageUnknown = ctx.fixAgeUnknown
        ctx.nearbyAddress?.let { address ->
            Spacer(Modifier.height(Space.xs))
            Text(
                if (approximate) "$address (approximate)" else address,
                style = MaterialTheme.typography.bodyLarge,
                color = c.textPrimary,
            )
        }
        if (ctx.hasLocation) {
            val lat = ctx.latitude ?: 0.0
            val lon = ctx.longitude ?: 0.0
            // A quantized/approximate fix is not shown to a precision it does not have.
            val coords = if (approximate) "%.4f, %.4f".format(lat, lon) else "%.5f, %.5f".format(lat, lon)
            Spacer(Modifier.height(Space.xxs))
            Text(coords, style = MaterialTheme.typography.bodySmall.merge(NumericStyle), color = c.textSecondary)
            ctx.accuracyMeters?.let {
                Text(
                    (if (approximate) "Approximate location, within about " else "Accuracy about ") +
                        "${it.roundToInt()} m",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.textSecondary,
                )
            }
            val fixMs = ctx.locationFixUtcMs
            if (fixMs != null) {
                Text(
                    when {
                        stale -> "Location from ${Format.time(Instant.ofEpochMilli(fixMs))} (may have changed)"
                        // No start/sync anchor: the fix has no knowable age, so say so instead of implying "now".
                        ageUnknown -> "Location from ${Format.time(Instant.ofEpochMilli(fixMs))} (age unknown)"
                        else -> "Location at ${Format.time(Instant.ofEpochMilli(fixMs))}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stale || ageUnknown) c.warning else c.textSecondary,
                )
            }
        } else {
            Spacer(Modifier.height(Space.xs))
            Text(
                "No location was available for this recording.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
            )
        }
    }
}

/**
 * Optional, foreground-only location opt-in. Shown only while the app lacks a location permission and never
 * triggers a request on its own: the user taps to grant. No background location is ever requested.
 */
@Composable
private fun LocationPermissionNudge() {
    val context = LocalContext.current
    val c = NoteBuddyTheme.colors
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        granted = result.values.any { it }
    }
    if (granted) return
    GlassCard(Modifier.fillMaxWidth().padding(top = Space.s)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Place, null, tint = c.textSecondary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Space.s))
            Text("Add where new recordings were made", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "Allow location while you use the app to tag new recordings with a nearby address. Used only on this phone, only while the app is open; never in the background.",
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.s))
        SecondaryButton(
            "Allow location",
            onClick = {
                launcher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun DetailsFooter(note: Note, onDelete: () -> Unit) {
    val c = NoteBuddyTheme.colors
    LocationPermissionNudge()
    Column(Modifier.fillMaxWidth().padding(top = Space.s, start = Space.xxs, end = Space.xxs)) {
        note.transcript?.let { t ->
            Text(
                "Transcribed on this phone with ${t.asrModel}; speakers labeled with ${t.diarizationModel} in ${"%.1f".format(t.processingMs / 1000.0)} s.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
            )
            Spacer(Modifier.height(Space.s))
        }
        QuietButton("Delete note", onClick = onDelete, color = c.danger, alignStart = true)
    }
}

@Composable
private fun PlayerBar(player: PlayerState, note: Note, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val peaks = rememberPeaks(note.audioPath)
    val segments = note.transcript?.segments.orEmpty()
    Column(
        modifier
            .fillMaxWidth()
            .frostedBlur(RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl), strong = true)
            .navigationBarsPadding()
            .padding(start = Space.l, end = Space.l, top = Space.m, bottom = Space.xs),
    ) {
        if (player.error != null) {
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = c.warning, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(Space.s))
                Text(player.error ?: "", style = MaterialTheme.typography.bodyMedium, color = c.textPrimary)
            }
            return@Column
        }
        Waveform(
            peaks = peaks,
            progress = player.progress,
            durationMs = player.durationMs,
            segments = segments,
            onSeek = player::seekToFraction,
            modifier = Modifier.fillMaxWidth().height(44.dp),
        )
        Spacer(Modifier.height(Space.xxs))
        // Elapsed and total under the ends of the waveform: they never compete with the controls
        // for width, so they stay on one line at large font scales.
        Row(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            Text(Format.duration(player.positionMs), style = MaterialTheme.typography.labelMedium.merge(NumericStyle), color = c.textSecondary, maxLines = 1)
            Spacer(Modifier.weight(1f))
            Text(Format.duration(player.durationMs), style = MaterialTheme.typography.labelMedium.merge(NumericStyle), color = c.textSecondary, maxLines = 1)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { player.skip(-10_000) }) { Icon(Icons.Rounded.Replay10, "Back 10 seconds", tint = c.textPrimary) }
            Box(
                Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(c.accent)
                    .clickable(enabled = player.ready, role = Role.Button, onClickLabel = if (player.playing) "Pause" else "Play") { player.toggle() }
                    .semantics { contentDescription = if (player.playing) "Pause" else "Play" },
                contentAlignment = Alignment.Center,
            ) {
                if (!player.ready) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = c.onAccent)
                } else {
                    Icon(if (player.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, tint = c.onAccent, modifier = Modifier.size(30.dp))
                }
            }
            IconButton(onClick = { player.skip(10_000) }) { Icon(Icons.Rounded.Forward10, "Forward 10 seconds", tint = c.textPrimary) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                Text(
                    "${if (player.speed % 1f == 0f) player.speed.toInt().toString() else player.speed.toString()}x",
                    style = MaterialTheme.typography.labelLarge.merge(NumericStyle),
                    color = c.textPrimary,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(c.fieldFill)
                        .clickable(role = Role.Button, onClickLabel = "Change playback speed") { player.cycleSpeed() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .semantics { contentDescription = "Playback speed ${player.speed}x" },
                )
            }
        }
    }
}

/* ---------- Sheets ---------- */

/**
 * The one review control: explicit Accept all (bulk, excluded from learning) and Finish review. Nothing here
 * marks the note reviewed by opening it; only Finish review does.
 */
@Composable
private fun ReviewBanner(
    note: Note,
    scope: kotlinx.coroutines.CoroutineScope,
    services: app.notebuddy.domain.NoteBuddyServices,
    messenger: app.notebuddy.ui.components.Messenger,
) {
    val c = NoteBuddyTheme.colors
    val review = note.transcript?.review ?: return
    val pending = review.corrections.count { it.decision == app.notebuddy.domain.CorrectionDecision.PENDING }
    val approved = review.approved
    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (approved) Icons.Rounded.Check else Icons.Rounded.RateReview,
                null,
                tint = if (approved) c.success else c.warning,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text(
                    if (approved) "Reviewed" else "Review the corrected transcript",
                    style = MaterialTheme.typography.titleSmall,
                    color = c.textPrimary,
                )
                Text(
                    when {
                        approved -> "These corrections were approved and can be learned from future notes."
                        pending > 0 -> "$pending correction${if (pending == 1) "" else "s"} still need a decision."
                        else -> "All corrections decided. Finish review to accept the note and learn from it."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = c.textSecondary,
                )
            }
        }
        if (!approved) {
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                if (pending > 0) {
                    SecondaryButton(
                        "Accept all",
                        icon = Icons.Rounded.Check,
                        onClick = {
                            scope.launch {
                                services.notes.acceptAllCorrections(note.uid).onFailure {
                                    messenger.show(it.message ?: "Could not accept all corrections")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                PrimaryButton(
                    "Finish review",
                    icon = Icons.Rounded.Check,
                    enabled = pending == 0,
                    onClick = {
                        scope.launch {
                            services.notes.finishTranscriptReview(note.uid).fold(
                                onSuccess = { messenger.show("Review finished") },
                                onFailure = { messenger.show(it.message ?: "Could not finish review") },
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MoreSheet(note: Note, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    SheetTitle(note.displayTitle())
    // Reachable whenever there is stable audio, so explicit audio-only is offered while a transcript is pending.
    if (app.notebuddy.core.store.NoteShareExport.hasStableAudio(note)) {
        val complete = app.notebuddy.core.store.NoteShareExport.hasCompleteTranscript(note)
        app.notebuddy.ui.components.ActionRow(Icons.Rounded.IosShare, "Share note", onClick = {
            sheets.show { ShareNoteSheet(note, sheets) }
        }, subtitle = if (complete) "Playable audio and the complete transcript" else "Audio, or the transcript once it is ready", showChevron = false)
    }
    // Markdown-only export stays separate and requires a transcript.
    if (note.transcript != null) {
        app.notebuddy.ui.components.ActionRow(Icons.Rounded.Description, "Share as Markdown", onClick = {
            sheets.hide()
            shareMarkdown(note, services, context, scope, messenger)
        }, subtitle = "Text only: speakers, tags and front matter", showChevron = false)
    }
    app.notebuddy.ui.components.ActionRow(Icons.Rounded.Refresh, "Reprocess", onClick = {
        sheets.hide()
        scope.launch {
            services.notes.reprocess(note.uid).fold(
                onSuccess = { messenger.show("Reprocessing. The transcript will be replaced.") },
                onFailure = { messenger.show(it.message ?: "Could not reprocess") },
            )
        }
    }, subtitle = "Transcribe and label speakers again", showChevron = false)
    app.notebuddy.ui.components.ActionRow(Icons.Rounded.DeleteOutline, "Delete", onClick = {
        sheets.show { DeleteSheet(note, sheets) }
    }, color = c.danger, showChevron = false)
}

@Composable
private fun DeleteSheet(note: Note, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    var alsoOnDevice by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    SheetTitle("Delete this note?", "\"${note.displayTitle()}\" and its transcript will be removed from this phone. This cannot be undone.")
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.s))
            .clickable(role = Role.Checkbox) { alsoOnDevice = !alsoOnDevice }
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = alsoOnDevice,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = c.danger, uncheckedColor = c.textSecondary, checkmarkColor = if (c.isDark) Color.Black else Color.White),
            modifier = Modifier.padding(horizontal = Space.s),
        )
        Column(Modifier.weight(1f)) {
            Text("Also delete from Note Buddy", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
            Text("Frees space on the device the next time it connects.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        }
    }
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        Box(Modifier.weight(1f)) {
            androidx.compose.material3.Button(
                onClick = {
                    busy = true
                    scope.launch {
                        services.notes.delete(note.uid, alsoOnDevice).fold(
                            onSuccess = {
                                sheets.hide()
                                if (nav.current is Route.Note) nav.pop()
                                messenger.show("Note deleted")
                            },
                            onFailure = {
                                busy = false
                                messenger.show(it.message ?: "Could not delete")
                            },
                        )
                    }
                },
                enabled = !busy,
                shape = CircleShape,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = c.danger, contentColor = if (c.isDark) Color(0xFF2A0707) else Color.White),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Delete", style = MaterialTheme.typography.labelLarge) }
        }
    }
}

private fun speakerPillLabel(s: Speaker): String {
    val state = when (s.identity) {
        app.notebuddy.domain.SpeakerIdentity.CONFIRMED -> "remembered voice"
        app.notebuddy.domain.SpeakerIdentity.MATCHED -> "possible match, needs confirmation"
        app.notebuddy.domain.SpeakerIdentity.LABELED -> "named on this note only"
        app.notebuddy.domain.SpeakerIdentity.UNAVAILABLE -> "no recognized voice"
        app.notebuddy.domain.SpeakerIdentity.UNKNOWN -> "unidentified"
    }
    return "${s.label}. $state. Open to identify"
}

/** One card listing every speaker that still needs a decision; each opens the identification sheet. */
@Composable
private fun IdentityCard(note: Note, sheets: SheetController) {
    val c = NoteBuddyTheme.colors
    val pending = remember(note.transcript) { note.transcript?.speakers?.filter { it.needsIdentification }.orEmpty() }
    if (pending.isEmpty()) return
    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.PersonSearch, null, tint = c.info, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(Space.s))
            Text(
                if (pending.size == 1) "1 voice to identify" else "${pending.size} voices to identify",
                style = MaterialTheme.typography.titleMedium,
                color = c.textPrimary,
            )
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "Recording and transcript are unaffected. Names may be remembered on this phone for future notes.",
            style = MaterialTheme.typography.bodyMedium,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.s))
        pending.forEach { s ->
            Spacer(Modifier.height(Space.xxs))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.s))
                    .clickable(role = Role.Button, onClickLabel = "Identify ${s.label}") {
                        sheets.show { IdentifySpeakerSheet(note, s, sheets) }
                    }
                    .heightIn(min = 48.dp)
                    .padding(vertical = Space.xxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpeakerAvatar(s.id, s.label, size = 28)
                Spacer(Modifier.width(Space.s))
                Column(Modifier.weight(1f)) {
                    Text(s.label, style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
                    Text(identityNote(s) ?: "Name this voice", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = c.textSecondary)
            }
        }
    }
}

/* Bottom of the note screen: identity management lives in Settings > Remembered voices. */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagSheet(note: Note, sheets: SheetController) {
    val services = LocalServices.current
    val scope = rememberCoroutineScope()
    val all by services.notes.notes.collectAsStateWithLifecycle()
    val suggestions = remember(all, note.tags) { all.flatMap { it.tags }.distinct().filter { it !in note.tags }.sorted() }
    var tag by remember { mutableStateOf("") }
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { requester.requestFocus() }
    fun add(value: String) {
        val v = value.trim().removePrefix("#").lowercase().replace(Regex("\\s+"), "-")
        if (v.isEmpty()) return
        sheets.hide()
        if (v !in note.tags) scope.launch { services.notes.setTags(note.uid, note.tags + v) }
    }
    SheetTitle("Add a tag", "Tags help you find notes and are included when you share as Markdown.")
    GlassTextField(
        value = tag,
        onValueChange = { tag = it },
        label = "Tag",
        placeholder = "e.g. ideas",
        imeAction = ImeAction.Done,
        onIme = { add(tag) },
        modifier = Modifier.focusRequester(requester),
    )
    if (suggestions.isNotEmpty()) {
        Spacer(Modifier.height(Space.l))
        SectionLabel("Used before")
        Spacer(Modifier.height(Space.xs))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            suggestions.forEach { s -> Pill("#$s", selected = false, onClick = { add(s) }, asToggle = false) }
        }
    }
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        PrimaryButton("Add", onClick = { add(tag) }, enabled = tag.isNotBlank(), modifier = Modifier.weight(1f))
    }
}

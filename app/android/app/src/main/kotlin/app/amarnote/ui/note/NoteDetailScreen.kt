package app.amarnote.ui.note

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amarnote.domain.Note
import app.amarnote.domain.NoteStatus
import app.amarnote.domain.ProcessingProgress
import app.amarnote.domain.Speaker
import app.amarnote.domain.SyncState
import app.amarnote.ui.Format
import app.amarnote.ui.LocalServices
import app.amarnote.ui.components.AmarProgressBar
import app.amarnote.ui.components.GlassIconButton
import app.amarnote.ui.components.GlassTextField
import app.amarnote.ui.components.GlassTopBar
import app.amarnote.ui.components.LocalMessenger
import app.amarnote.ui.components.LocalSheets
import app.amarnote.ui.components.MessageState
import app.amarnote.ui.components.Pill
import app.amarnote.ui.components.PrimaryButton
import app.amarnote.ui.components.QuietButton
import app.amarnote.ui.components.SecondaryButton
import app.amarnote.ui.components.SectionLabel
import app.amarnote.ui.components.SheetController
import app.amarnote.ui.components.SheetTitle
import app.amarnote.ui.components.SpeakerAvatar
import app.amarnote.ui.components.StatusChip
import app.amarnote.ui.components.displayStatus
import app.amarnote.ui.components.label
import app.amarnote.ui.displayTitle
import app.amarnote.ui.glass.GlassCard
import app.amarnote.ui.glass.HazeLayer
import app.amarnote.ui.glass.LocalHazeState
import app.amarnote.ui.glass.frostedBlur
import app.amarnote.ui.nav.LocalNavAnimatedScope
import app.amarnote.ui.nav.LocalNavigator
import app.amarnote.ui.nav.Route
import app.amarnote.ui.nav.sharedNoteBounds
import app.amarnote.ui.theme.AmarTheme
import app.amarnote.ui.theme.NumericStyle
import app.amarnote.ui.theme.Radius
import app.amarnote.ui.theme.Space
import app.amarnote.ui.theme.speaker
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private sealed interface DetailRow {
    val key: String

    data object Header : DetailRow { override val key = "header" }
    data object Status : DetailRow { override val key = "status" }
    data object TranscriptLabel : DetailRow { override val key = "t-label" }
    data class Turn(val index: Int) : DetailRow { override val key = "turn-$index" }
    data object SyncCard : DetailRow { override val key = "sync" }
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
    val c = AmarTheme.colors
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
    val c = AmarTheme.colors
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

    val rows = remember(note.status, turns.size) {
        buildList {
            add(DetailRow.Header)
            if (note.status != NoteStatus.READY) add(DetailRow.Status)
            if (turns.isNotEmpty()) {
                add(DetailRow.TranscriptLabel)
                turns.indices.forEach { add(DetailRow.Turn(it)) }
            }
            if (note.status == NoteStatus.READY) add(DetailRow.SyncCard)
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
                    }, onSyncDevice = {
                        scope.launch {
                            services.device.syncNow().fold(
                                onSuccess = { messenger.show(if (it == 0) "Nothing new on the device" else "Transferring $it note${if (it == 1) "" else "s"}") },
                                onFailure = { messenger.show(it.message ?: "Could not reach the device") },
                            )
                        }
                    })
                    DetailRow.TranscriptLabel -> SectionLabel("Transcript", Modifier.padding(top = Space.s, start = Space.xxs))
                    is DetailRow.Turn -> {
                        val turn = turns[row.index]
                        val speaker = transcript?.speakers?.firstOrNull { it.id == turn.segment.speakerId }
                        TurnBlock(
                            turn = turn,
                            speaker = speaker,
                            activeWord = activeWord,
                            onSeek = { ms ->
                                player.seekTo(ms)
                                if (!player.playing && player.ready) player.toggle()
                            },
                            onRename = { sheets.show { RenameSpeakerSheet(note, speaker ?: Speaker(turn.segment.speakerId, "Speaker ${turn.segment.speakerId + 1}"), sheets) } },
                        )
                    }
                    DetailRow.SyncCard -> SyncCard(note, context)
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
                if (transcript != null) GlassIconButton(Icons.Rounded.IosShare, "Share as Markdown", onClick = { shareMarkdown(note, services, context, scope, messenger) })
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
    services: app.amarnote.domain.AmarServices,
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
    messenger: app.amarnote.ui.components.Messenger,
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
    val c = AmarTheme.colors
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
                    onClick = { sheets.show { RenameSpeakerSheet(note, s, sheets) } },
                    leading = { SpeakerAvatar(s.id, s.label, size = 20) },
                    asToggle = false,
                    a11yLabel = "${s.label}. Rename speaker",
                )
            }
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
    val c = AmarTheme.colors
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
                    Text("Still on your Amar Note", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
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
                AmarProgressBar(if (note.status == NoteStatus.QUEUED) 0f else progress?.fraction)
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

@Composable
private fun SyncCard(note: Note, context: Context) {
    val c = AmarTheme.colors
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val settings by services.sync.settings.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    val configured = settings.githubRepo != null && settings.tokenConfigured
    val sync = note.sync

    fun syncNow() {
        scope.launch {
            busy = true
            services.sync.syncNote(note.uid).fold(
                onSuccess = { messenger.show("Synced to ${settings.githubRepo}") },
                onFailure = { messenger.show(it.message ?: "Sync failed") },
            )
            busy = false
        }
    }

    GlassCard(Modifier.fillMaxWidth().padding(top = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CloudSync, null, tint = if (sync is SyncState.Failed) c.warning else c.info, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(Space.s))
            Text("GitHub sync", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
        }
        Spacer(Modifier.height(Space.xs))
        val (line, lineColor) = when {
            !configured -> "Sync is not set up. Notes stay only on this phone." to c.textSecondary
            sync is SyncState.Synced -> "Synced ${Format.ago(sync.at).lowercase()} to ${settings.githubRepo}/${settings.folder}" to c.textSecondary
            sync is SyncState.Failed -> sync.message to c.warning
            sync is SyncState.Pending -> "Waiting to sync." to c.textSecondary
            else -> "Not synced yet." to c.textSecondary
        }
        Text(line, style = MaterialTheme.typography.bodyLarge, color = lineColor)
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
            if (!configured) {
                SecondaryButton("Set up sync", onClick = { nav.selectTab(Route.Settings) })
            } else {
                SecondaryButton(
                    if (sync is SyncState.Synced) "Sync again" else if (sync is SyncState.Failed) "Retry" else "Sync now",
                    onClick = ::syncNow,
                    loading = busy || sync is SyncState.Pending,
                )
                if (sync is SyncState.Synced) {
                    QuietButton("Open", onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sync.url)))
                        } catch (e: ActivityNotFoundException) {
                            messenger.show("No app can open this link")
                        }
                    })
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = c.accent, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun DetailsFooter(note: Note, onDelete: () -> Unit) {
    val c = AmarTheme.colors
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
    val c = AmarTheme.colors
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

@Composable
private fun MoreSheet(note: Note, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = AmarTheme.colors
    SheetTitle(note.displayTitle())
    if (note.transcript != null) {
        app.amarnote.ui.components.ActionRow(Icons.Rounded.IosShare, "Share as Markdown", onClick = {
            sheets.hide()
            shareMarkdown(note, services, context, scope, messenger)
        }, subtitle = "Same format as the GitHub sync", showChevron = false)
    }
    app.amarnote.ui.components.ActionRow(Icons.Rounded.Refresh, "Reprocess", onClick = {
        sheets.hide()
        scope.launch {
            services.notes.reprocess(note.uid).fold(
                onSuccess = { messenger.show("Reprocessing. The transcript will be replaced.") },
                onFailure = { messenger.show(it.message ?: "Could not reprocess") },
            )
        }
    }, subtitle = "Transcribe and label speakers again", showChevron = false)
    app.amarnote.ui.components.ActionRow(Icons.Rounded.DeleteOutline, "Delete", onClick = {
        sheets.show { DeleteSheet(note, sheets) }
    }, color = c.danger, showChevron = false)
}

@Composable
private fun DeleteSheet(note: Note, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val c = AmarTheme.colors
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
            Text("Also delete from Amar Note", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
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

@Composable
private fun RenameSpeakerSheet(note: Note, speaker: Speaker, sheets: SheetController) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = AmarTheme.colors
    var name by remember(speaker) { mutableStateOf(speaker.label) }
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { requester.requestFocus() }
    fun save() {
        val v = name.trim()
        if (v.isEmpty()) return
        sheets.hide()
        scope.launch { services.notes.renameSpeaker(note.uid, speaker.id, v).onFailure { messenger.show(it.message ?: "Could not rename") } }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SpeakerAvatar(speaker.id, name.ifBlank { speaker.label }, size = 36)
        Spacer(Modifier.width(Space.s))
        Text("Rename speaker", style = MaterialTheme.typography.titleLarge, color = c.textPrimary)
    }
    Spacer(Modifier.height(Space.xs))
    Text("Applies to every turn by this voice in this note.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
    Spacer(Modifier.height(Space.l))
    GlassTextField(
        value = name,
        onValueChange = { name = it },
        label = "Name",
        imeAction = ImeAction.Done,
        onIme = ::save,
        modifier = Modifier.focusRequester(requester),
        isError = name.isBlank(),
        supporting = if (name.isBlank()) "Enter a name" else null,
    )
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        PrimaryButton("Save", onClick = ::save, enabled = name.isNotBlank(), modifier = Modifier.weight(1f))
    }
}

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
    SheetTitle("Add a tag", "Tags become Obsidian tags in the synced Markdown.")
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

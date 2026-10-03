package app.notebuddy.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FilterListOff
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.Wifi
import app.notebuddy.ui.onboarding.LOCAL_NETWORK
import app.notebuddy.ui.device.rememberDeviceSync
import app.notebuddy.domain.DeviceState
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.ModelStatus
import app.notebuddy.domain.Note
import app.notebuddy.domain.NoteStatus
import app.notebuddy.domain.ProcessingProgress
import app.notebuddy.domain.needsIdentification
import app.notebuddy.ui.Format
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.NoteBuddyProgressBar
import app.notebuddy.ui.components.DisplayStatus
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.MessageState
import app.notebuddy.ui.components.Pill
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SpeakerAvatar
import app.notebuddy.ui.components.StatusChip
import app.notebuddy.ui.components.StatusDot
import app.notebuddy.ui.components.displayStatus
import app.notebuddy.ui.components.label
import app.notebuddy.ui.device.RecordingPill
import app.notebuddy.ui.device.batteryColor
import app.notebuddy.ui.device.batteryIcon
import app.notebuddy.ui.device.color
import app.notebuddy.ui.device.linkLabel
import app.notebuddy.ui.displayTitle
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.glass.frostedBlur
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.nav.Route
import app.notebuddy.ui.nav.sharedNoteBounds
import app.notebuddy.ui.snippet
import app.notebuddy.ui.tabContentBottomPadding
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Radius
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/**
 * The local calendar date, refreshed just after each midnight and whenever the screen resumes, so
 * "Today" and "Yesterday" never go stale while the app stays open across midnight.
 */
@Composable
private fun rememberToday(): LocalDate {
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val today by produceState(LocalDate.now(), resumes) {
        while (true) {
            val zone = ZoneId.systemDefault()
            value = LocalDate.now(zone)
            val nextMidnight = value.plusDays(1).atStartOfDay(zone).toInstant()
            delay(ChronoUnit.MILLIS.between(java.time.Instant.now(), nextMidnight).coerceAtLeast(0) + 1_000)
        }
    }
    return today
}

/** Fades the start and end of a horizontal list when more content is scrollable that way. */
private fun Modifier.edgeFade(state: LazyListState, width: androidx.compose.ui.unit.Dp = 28.dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val w = width.toPx()
        if (state.canScrollBackward) {
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = w), size = size.copy(width = w), blendMode = BlendMode.DstIn)
        }
        if (state.canScrollForward) {
            drawRect(
                Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - w, endX = size.width),
                topLeft = androidx.compose.ui.geometry.Offset(size.width - w, 0f),
                size = size.copy(width = w),
                blendMode = BlendMode.DstIn,
            )
        }
    }

private enum class StatusFilter(val label: String) {
    PROCESSING("In progress"),
    READY("Ready"),
    FAILED("Failed"),
    NEEDS_REVIEW("Needs review"),
    ON_DEVICE("On device");

    fun matches(note: Note): Boolean = when (this) {
        PROCESSING -> note.status in setOf(NoteStatus.RECORDING, NoteStatus.TRANSFERRING, NoteStatus.QUEUED, NoteStatus.TRANSCRIBING, NoteStatus.DIARIZING, NoteStatus.SUGGESTING)
        READY -> note.displayStatus() == DisplayStatus.READY
        FAILED -> note.status == NoteStatus.FAILED
        NEEDS_REVIEW -> note.displayStatus() == DisplayStatus.NEEDS_REVIEW
        ON_DEVICE -> note.status == NoteStatus.ON_DEVICE
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current

    val notes by services.notes.notes.collectAsStateWithLifecycle()
    val device by services.device.state.collectAsStateWithLifecycle()
    val active by services.processing.active.collectAsStateWithLifecycle()
    val backlog by services.processing.backlog.collectAsStateWithLifecycle()
    val models by services.models.models.collectAsStateWithLifecycle()
    val modelsReady by services.models.allReady.collectAsStateWithLifecycle()
    val missingPermissions by services.device.missingPermissions.collectAsStateWithLifecycle()
    val lanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        services.device.onPermissionsChanged()
    }
    // Permissions can change in system settings while the app is in the background.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { services.device.onPermissionsChanged() }

    var query by rememberSaveable { mutableStateOf("") }
    var statusFilter by rememberSaveable { mutableStateOf<StatusFilter?>(null) }
    var tagFilter by rememberSaveable { mutableStateOf<String?>(null) }
    val searchFlow = remember(query) { if (query.isBlank()) services.notes.notes else services.notes.search(query.trim()) }
    val searched by searchFlow.collectAsStateWithLifecycle(initialValue = notes)
    val filtered = remember(searched, statusFilter, tagFilter) {
        searched.filter { n -> (statusFilter?.matches(n) ?: true) && (tagFilter?.let { it in n.tags } ?: true) }
    }
    val tags = remember(notes) { notes.flatMap { it.tags }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key } }
    val statusCounts = remember(notes) { StatusFilter.entries.associateWith { f -> notes.count(f::matches) } }
    val groups = remember(filtered) { Format.groupByDay(filtered) { it.createdAt } }
    val today = rememberToday()
    // Voices still awaiting a decision, surfaced once per note in a single banner.
    val pendingVoiceNotes = remember(notes) {
        notes.filter { it.transcript?.speakers?.any { s -> s.needsIdentification } == true }
    }
    val pendingVoicesCount = pendingVoiceNotes.size
    val pendingVoicesFirst = pendingVoiceNotes.firstOrNull()?.uid

    var refreshing by remember { mutableStateOf(false) }
    val refresh = rememberDeviceSync(
        onResult = { result ->
            messenger.show(result.fold(
                onSuccess = { n -> if (n == 0) "No new notes on the device" else "$n new note${if (n == 1) "" else "s"} from the device" },
                onFailure = { it.message ?: "Could not reach the device" },
            ))
        },
        onBusyChanged = { refreshing = it },
    )

    val density = LocalDensity.current
    var headerHeight by remember { mutableIntStateOf(0) }
    val headerDp = with(density) { headerHeight.toDp() }
    val haze = LocalHazeState.current
    val pullState = rememberPullToRefreshState()

    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = refresh,
            state = pullState,
            modifier = Modifier.fillMaxSize(),
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = refreshing,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = headerDp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    color = NoteBuddyTheme.colors.accent,
                )
            },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().hazeSource(haze, zIndex = HazeLayer.CONTENT),
                contentPadding = PaddingValues(top = headerDp + Space.m, bottom = tabContentBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                val current = active
                if (LOCAL_NETWORK in missingPermissions) {
                    item(key = "lan") {
                        LocalNetworkBanner(
                            onAllow = { lanLauncher.launch(arrayOf(LOCAL_NETWORK)) },
                            modifier = Modifier.animateItem().padding(horizontal = Space.gutter),
                        )
                    }
                }
                if (!modelsReady) {
                    item(key = "models") {
                        ModelsBanner(models, onDownload = { scope.launch { services.models.downloadAll() } }, modifier = Modifier.animateItem().padding(horizontal = Space.gutter))
                    }
                }
                if (pendingVoicesCount > 0) {
                    item(key = "voices") {
                        PendingVoicesBanner(
                            count = pendingVoicesCount,
                            onOpen = { pendingVoicesFirst?.let { nav.push(Route.Note(it)) } },
                            modifier = Modifier.animateItem().padding(horizontal = Space.gutter),
                        )
                    }
                }
                if (current != null) {
                    item(key = "processing") {
                        ProcessingBanner(
                            progress = current,
                            note = notes.firstOrNull { it.uid == current.noteUid },
                            backlog = backlog,
                            onOpen = { nav.push(Route.Note(current.noteUid)) },
                            modifier = Modifier.animateItem().padding(horizontal = Space.gutter),
                        )
                    }
                }
                if (notes.isNotEmpty()) {
                    item(key = "search") {
                        SearchField(
                            query = query,
                            onQuery = { query = it },
                            onDone = { focus.clearFocus() },
                            modifier = Modifier.padding(horizontal = Space.gutter).padding(top = Space.xxs),
                        )
                    }
                    item(key = "filters") {
                        val rowState = rememberLazyListState()
                        LazyRow(
                            state = rowState,
                            modifier = Modifier.edgeFade(rowState),
                            contentPadding = PaddingValues(horizontal = Space.gutter),
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                        ) {
                            item(key = "all") {
                                Pill(
                                    text = "All ${notes.size}",
                                    selected = statusFilter == null && tagFilter == null,
                                    onClick = {
                                        statusFilter = null
                                        tagFilter = null
                                    },
                                )
                            }
                            items(StatusFilter.entries.filter { (statusCounts[it] ?: 0) > 0 || statusFilter == it }, key = { "s-${it.name}" }) { f ->
                                Pill(
                                    text = "${f.label} ${statusCounts[f] ?: 0}",
                                    selected = statusFilter == f,
                                    onClick = { statusFilter = if (statusFilter == f) null else f },
                                )
                            }
                            items(tags, key = { "t-$it" }) { tag ->
                                Pill(text = "#$tag", selected = tagFilter == tag, onClick = { tagFilter = if (tagFilter == tag) null else tag })
                            }
                        }
                    }
                }
                when {
                    notes.isEmpty() -> item(key = "empty") {
                        EmptyNotes(device = device, refreshing = refreshing, onSync = refresh, onPair = { nav.push(Route.Pair) })
                    }
                    filtered.isEmpty() -> item(key = "nomatch") {
                        MessageState(
                            icon = Icons.Rounded.FilterListOff,
                            title = "Nothing matches",
                            body = if (query.isNotBlank()) "No note mentions \"${query.trim()}\" with these filters." else "No notes have this combination of filters.",
                        ) {
                            SecondaryButton("Clear search and filters", onClick = {
                                query = ""
                                statusFilter = null
                                tagFilter = null
                            })
                        }
                    }
                    else -> groups.forEach { (date, dayNotes) ->
                        item(key = "day-$date") {
                            DayHeader(date, today, dayNotes.size, Modifier.animateItem().padding(horizontal = Space.gutter).padding(top = Space.s))
                        }
                        items(dayNotes, key = { it.uid }) { note ->
                            NoteCard(
                                note = note,
                                progress = current?.takeIf { it.noteUid == note.uid },
                                onClick = { nav.push(Route.Note(note.uid)) },
                                modifier = Modifier.animateItem().padding(horizontal = Space.gutter),
                            )
                        }
                    }
                }
            }
        }

        HomeHeader(
            device = device,
            refreshing = refreshing,
            onSync = refresh,
            onDevice = { nav.selectTab(Route.Device) },
            onPair = { nav.push(Route.Pair) },
            modifier = Modifier.onSizeChanged { headerHeight = it.height },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeHeader(
    device: DeviceState,
    refreshing: Boolean,
    onSync: () -> Unit,
    onDevice: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = NoteBuddyTheme.colors
    app.notebuddy.ui.components.GlassTopBar(
        modifier = modifier,
        title = { ScreenTitle("Notes") },
        actions = {
            if (refreshing) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = c.accent)
                }
            } else {
                GlassIconButton(Icons.Rounded.Sync, contentDescription = "Sync now", onClick = onSync)
            }
        },
        below = {
            Spacer(Modifier.height(Space.xxs))
            if (device.link == LinkState.UNPAIRED) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.m))
                        .background(c.fieldFill)
                        .border(1.dp, c.divider, RoundedCornerShape(Radius.m))
                        .clickable(role = Role.Button, onClickLabel = "Pair a device", onClick = onPair)
                        .heightIn(min = 52.dp)
                        .padding(horizontal = Space.m, vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Bluetooth, null, tint = c.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(Space.s))
                    Text("No Note Buddy paired", style = MaterialTheme.typography.titleSmall, color = c.textPrimary, modifier = Modifier.weight(1f))
                    Text("Pair", style = MaterialTheme.typography.labelLarge, color = c.accent)
                }
            } else {
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.m))
                        .background(c.fieldFill)
                        .border(1.dp, c.divider, RoundedCornerShape(Radius.m))
                        .clickable(role = Role.Button, onClickLabel = "Open device", onClick = onDevice)
                        .clearAndSetSemantics {
                            contentDescription = buildList {
                                add("${device.name ?: "Note Buddy"}, ${device.linkLabel()}")
                                device.batteryPct?.let { add("Battery $it percent" + if (device.charging == true) ", charging" else "") }
                                if (device.pendingNotes > 0) add("${device.pendingNotes} waiting")
                                if (device.recording) add("Recording now")
                            }.joinToString(". ")
                        }
                        .heightIn(min = 52.dp)
                        .padding(horizontal = Space.m, vertical = Space.xs),
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                    verticalArrangement = Arrangement.spacedBy(Space.xxs),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(device.link.color(c), pulsing = device.link == LinkState.TRANSFERRING || device.link == LinkState.SEARCHING, size = 8)
                        Spacer(Modifier.width(Space.xs))
                        Column {
                            Text(device.name ?: "Note Buddy", style = MaterialTheme.typography.titleSmall, color = c.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(device.linkLabel(), style = MaterialTheme.typography.bodySmall, color = c.textSecondary, maxLines = 1)
                        }
                    }
                    if (device.batteryPct != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.semantics(mergeDescendants = true) {
                                contentDescription = "Battery ${device.batteryPct} percent" + if (device.charging == true) ", charging" else ""
                            },
                        ) {
                            Icon(batteryIcon(device.batteryPct, device.charging), null, tint = batteryColor(device.batteryPct, c), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("${device.batteryPct}%", style = MaterialTheme.typography.labelLarge.merge(NumericStyle), color = batteryColor(device.batteryPct, c))
                            if (device.charging == true) Icon(Icons.Rounded.Bolt, null, tint = c.warning, modifier = Modifier.size(16.dp))
                        }
                    }
                    if (device.pendingNotes > 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Download, null, tint = c.textSecondary, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("${device.pendingNotes} waiting", style = MaterialTheme.typography.labelLarge.merge(NumericStyle), color = c.textPrimary)
                        }
                    }
                    if (device.recording) RecordingPill()
                }
            }
        },
    )
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, onDone: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.textPrimary),
        cursorBrush = SolidColor(c.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onDone() }),
        modifier = modifier.fillMaxWidth().semantics { contentDescription = "Search notes" },
        decorationBox = { inner ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clip(CircleShape)
                    .background(c.glassFill)
                    .border(1.dp, c.divider, CircleShape)
                    .padding(start = Space.m, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Search, null, tint = c.textSecondary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(Space.s))
                Box(Modifier.weight(1f).padding(vertical = 14.dp)) {
                    if (query.isEmpty()) Text("Search titles, words, tags, speakers", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Close, contentDescription = "Clear search", tint = c.textSecondary) }
                } else {
                    Spacer(Modifier.width(Space.s))
                }
            }
        },
    )
}

@Composable
private fun DayHeader(date: LocalDate, today: LocalDate, count: Int, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    Row(modifier.fillMaxWidth().semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.Bottom) {
        Text(Format.dayLabel(date, today), style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
        Spacer(Modifier.width(Space.xs))
        Text("$count note${if (count == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall, color = c.textSecondary, modifier = Modifier.padding(bottom = 2.dp))
    }
}

@Composable
private fun ProcessingBanner(progress: ProcessingProgress, note: Note?, backlog: Int, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    GlassCard(modifier = modifier.fillMaxWidth(), onClick = onOpen, onClickLabel = "Open note", contentPadding = PaddingValues(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                val f = progress.fraction
                if (f != null) {
                    CircularProgressIndicator(progress = { f }, modifier = Modifier.size(40.dp), color = c.accent, trackColor = c.accent.copy(alpha = 0.18f), strokeWidth = 3.dp, gapSize = 0.dp)
                } else {
                    CircularProgressIndicator(modifier = Modifier.size(40.dp), color = c.accent, trackColor = c.accent.copy(alpha = 0.18f), strokeWidth = 3.dp)
                }
            }
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                // Percent lives beside the label, not inside the ring, so it keeps its unit and
                // survives large font scales.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(progress.stage.label(), style = MaterialTheme.typography.titleSmall, color = c.textPrimary, modifier = Modifier.weight(1f, fill = false))
                    progress.fraction?.let {
                        Spacer(Modifier.width(Space.xs))
                        Text(
                            // Minutes of audio done, not just a percent: on a long note the percent moves too
                            // slowly to tell "working" from "stuck".
                            (note?.let { n -> n.durationMs.takeIf { d -> d > 0 }?.let { d -> " ${(it * d / 60_000f).toInt()}/${d / 60_000} min" } } ?: "") +
                                " ${(it * 100).toInt()}%",
                            style = MaterialTheme.typography.titleSmall.merge(NumericStyle),
                            color = c.accent,
                        )
                    }
                }
                Text(
                    note?.displayTitle() ?: "Voice note",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        NoteBuddyProgressBar(progress.fraction)
        Spacer(Modifier.height(Space.xs))
        Text(
            "On this phone. Nothing leaves it." + if (backlog > 1) "  ${backlog - 1} more waiting." else "",
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
        )
    }
}

@Composable
private fun ModelsBanner(models: List<ModelStatus>, onDownload: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val busy = models.filter { it.state == ModelState.DOWNLOADING || it.state == ModelState.VERIFYING }
    val total = models.sumOf { it.sizeBytes }
    val done = models.sumOf { m ->
        when (m.state) {
            ModelState.READY, ModelState.VERIFYING -> m.sizeBytes
            ModelState.DOWNLOADING -> (m.sizeBytes * (m.progress ?: 0f)).toLong()
            else -> 0L
        }
    }
    val failed = models.firstOrNull { it.state == ModelState.FAILED }
    GlassCard(modifier.fillMaxWidth(), contentPadding = PaddingValues(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(c.warning.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Download, null, tint = c.warning, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text(
                    if (busy.isNotEmpty()) "Downloading speech models" else "Speech models needed",
                    style = MaterialTheme.typography.titleSmall,
                    color = c.textPrimary,
                )
                Text(
                    failed?.error ?: if (busy.isNotEmpty()) "${Format.bytes(done)} of ${Format.bytes(total)}. Notes wait until this finishes." else "Notes wait in the queue until the models are on this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (failed != null) c.danger else c.textSecondary,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        if (busy.isNotEmpty()) {
            NoteBuddyProgressBar(if (total > 0) done.toFloat() / total else null)
        } else {
            PrimaryButton(if (failed != null) "Try again" else "Download ${Format.bytes(total)}", onClick = onDownload, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun PendingVoicesBanner(count: Int, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    GlassCard(modifier.fillMaxWidth(), contentPadding = PaddingValues(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(c.info.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.RecordVoiceOver, null, tint = c.info, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text(
                    if (count == 1) "1 note has voices to identify" else "$count notes have voices to identify",
                    style = MaterialTheme.typography.titleSmall,
                    color = c.textPrimary,
                )
                Text(
                    "Name them once to recognize them in future recordings. Recording and transcripts are unaffected.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        SecondaryButton("Review voices", onClick = onOpen, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun LocalNetworkBanner(onAllow: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    GlassCard(modifier.fillMaxWidth(), contentPadding = PaddingValues(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(c.warning.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Wifi, null, tint = c.warning, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(Space.s))
            Column(Modifier.weight(1f)) {
                Text("Allow local network access", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
                Text(
                    "Recordings come over your home Wi-Fi from the Note Buddy. Android needs your OK first.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary,
                )
            }
        }
        Spacer(Modifier.height(Space.s))
        PrimaryButton("Allow", onClick = onAllow, modifier = Modifier.fillMaxWidth())
    }
}

private fun Note.cardBody(): String? = when (displayStatus()) {
    DisplayStatus.NEEDS_REVIEW -> "Review the corrected transcript before it is treated as final."
    DisplayStatus.ON_DEVICE -> "Still on your Note Buddy. It moves here on the next sync."
    DisplayStatus.TRANSFERRING -> "Arriving over Wi-Fi..."
    DisplayStatus.RECORDING -> "Recording on this phone..."
    DisplayStatus.QUEUED -> "Waiting its turn to be transcribed."
    DisplayStatus.TRANSCRIBING, DisplayStatus.LABELING -> snippet() ?: "Transcribing on this phone..."
    DisplayStatus.SUGGESTING -> snippet() ?: "Summarizing and suggesting actions..."
    DisplayStatus.FAILED -> error ?: "Processing failed. Open to retry."
    DisplayStatus.READY -> snippet()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteCard(note: Note, progress: ProcessingProgress?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val shape = RoundedCornerShape(Radius.l)
    val status = note.displayStatus()
    // One announcement for the whole card, title first. A contentDescription on any child would
    // otherwise replace the merged text and TalkBack would skip the title.
    val spoken = remember(note, progress?.fraction) {
        buildList {
            add(note.displayTitle())
            add("${Format.time(note.createdAt)}, ${Format.durationSpoken(note.durationMs)}")
            add(status.label + (progress?.fraction?.let { " ${(it * 100).toInt()} percent" } ?: ""))
            note.cardBody()?.let { add(if (it.length > 160) it.take(160).substringBeforeLast(' ') + "..." else it) }
            note.transcript?.speakers?.takeIf { it.isNotEmpty() }?.let { s -> add(s.joinToString(prefix = "Speakers: ") { it.label }) }
            if (note.tags.isNotEmpty()) add(note.tags.joinToString(prefix = "Tags: "))
        }.joinToString(". ")
    }
    GlassCard(
        modifier = modifier.fillMaxWidth().sharedNoteBounds(note.uid, shape),
        a11yLabel = spoken,
        shape = shape,
        onClick = onClick,
        onClickLabel = "Open note",
        contentPadding = PaddingValues(start = Space.l, end = Space.m, top = Space.m, bottom = Space.m),
    ) {
        // Flow so that at large font sizes the chip drops below the time instead of squeezing it.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(Space.xxs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${Format.time(note.createdAt)}\u00A0\u00A0·\u00A0\u00A0${Format.duration(note.durationMs)}",
                style = MaterialTheme.typography.labelMedium.merge(NumericStyle),
                color = c.textSecondary,
                modifier = Modifier.padding(end = Space.xs).semantics {
                    contentDescription = "${Format.time(note.createdAt)}, ${Format.durationSpoken(note.durationMs)}"
                },
            )
            StatusChip(status)
        }
        Spacer(Modifier.height(10.dp))
        Text(note.displayTitle(), style = MaterialTheme.typography.titleMedium, color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val body = note.cardBody()
        if (body != null) {
            Spacer(Modifier.height(Space.xxs))
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = if (note.displayStatus() == DisplayStatus.FAILED) c.danger else c.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AnimatedVisibility(progress != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            Column {
                Spacer(Modifier.height(Space.s))
                NoteBuddyProgressBar(progress?.fraction)
            }
        }
        val speakers = note.transcript?.speakers.orEmpty()
        if (speakers.isNotEmpty() || note.tags.isNotEmpty()) {
            Spacer(Modifier.height(Space.s))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xxs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (speakers.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.semantics(mergeDescendants = true) {
                            contentDescription = speakers.joinToString(prefix = "Speakers: ") { it.label }
                        },
                    ) {
                        speakers.take(3).forEachIndexed { i, s ->
                            SpeakerAvatar(s.id, s.label, size = 22, modifier = Modifier.offset(x = (-6 * i).dp).border(1.5.dp, c.backdropBase.copy(alpha = 0.6f), CircleShape))
                        }
                        if (speakers.size > 3) Text("+${speakers.size - 3}", style = MaterialTheme.typography.labelSmall, color = c.textSecondary)
                    }
                }
                note.tags.forEach { tag ->
                    Text(
                        "#$tag",
                        style = MaterialTheme.typography.labelMedium,
                        color = c.accent,
                        modifier = Modifier.clip(CircleShape).background(c.accentSoft).padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyNotes(device: DeviceState, refreshing: Boolean, onSync: () -> Unit, onPair: () -> Unit) {
    if (device.link == LinkState.UNPAIRED) {
        MessageState(
            icon = Icons.Rounded.Bluetooth,
            title = "Pair your Note Buddy",
            body = "Once paired, recordings arrive here and are transcribed on this phone.",
        ) {
            PrimaryButton("Pair a device", onClick = onPair)
        }
    } else {
        MessageState(
            icon = Icons.Rounded.Mic,
            title = "No notes yet",
            body = "Press record on your Note Buddy. New notes arrive here on their own, or pull down to sync now.",
        ) {
            SecondaryButton("Sync now", onClick = onSync, loading = refreshing, icon = Icons.Rounded.Sync)
        }
    }
}

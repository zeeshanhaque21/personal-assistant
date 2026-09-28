package app.notebuddy.ui.record

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.RecordingState
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.NoteBuddyProgressBar
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.nav.Route
import app.notebuddy.ui.tabContentBottomPadding
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch

/**
 * Record a note on this phone (P2). One big button starts and stops; the live transcript below it is the
 * streaming preview (Q31/Q37), which fills in as the model recognizes speech and is replaced by the real
 * pipeline transcript once the note is processed.
 */
@Composable
fun RecordScreen() {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by services.recorder.state.collectAsStateWithLifecycle()
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    var topPx by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) messenger.show("Microphone permission is needed to record")
    }
    // Ask once on arrival so the first tap on Record starts capture instead of a permission dialog.
    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .hazeSource(haze, zIndex = HazeLayer.CONTENT)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter)
                .padding(top = with(density) { topPx.toDp() } + Space.m, bottom = tabContentBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            TimerCard(state)
            Controls(
                state = state,
                busy = busy,
                onToggle = {
                    val wasActive = state.active
                    busy = true
                    scope.launch {
                        val result = if (wasActive) services.recorder.stop() else services.recorder.start()
                        busy = false
                        result.onFailure { messenger.show(it.message ?: "Could not record") }
                        // Stopping hands the note to the pipeline, so send the user to the list to watch it land.
                        if (wasActive) nav.selectTab(Route.Home)
                    }
                },
                onPause = {
                    scope.launch {
                        val r = if (state.paused) services.recorder.resume() else services.recorder.pause()
                        r.onFailure { messenger.show(it.message ?: "Could not pause") }
                    }
                },
            )
            LivePreview(state)
        }

        GlassTopBar(
            title = { ScreenTitle("Record") },
            modifier = Modifier.onSizeChanged { topPx = it.height },
        )
    }
}

@Composable
private fun TimerCard(state: RecordingState) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        Text(
            text = clock(state.elapsedMs),
            style = MaterialTheme.typography.displayMedium.merge(NumericStyle),
            color = c.textPrimary,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Elapsed ${spoken(state.elapsedMs)}" },
        )
        Spacer(Modifier.height(Space.xs))
        LevelMeter(level = state.level, paused = state.paused, recording = state.active)
    }
}

/** The input level, one bar per 5% so the meter reads without animation jitter. */
@Composable
private fun LevelMeter(level: Float, paused: Boolean, recording: Boolean) {
    val c = NoteBuddyTheme.colors
    val animated by animateFloatAsState(if (paused || !recording) 0f else level, label = "level")
    NoteBuddyProgressBar(progress = animated.coerceIn(0f, 1f), color = if (paused) c.warning else c.accent)
    Spacer(Modifier.height(Space.xs))
    Text(
        text = when {
            !recording -> "Ready"
            paused -> "Paused"
            else -> "Listening"
        },
        style = MaterialTheme.typography.labelMedium,
        color = if (paused) c.warning else c.textSecondary,
    )
}

@Composable
private fun Controls(state: RecordingState, busy: Boolean, onToggle: () -> Unit, onPause: () -> Unit) {
    val c = NoteBuddyTheme.colors
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(132.dp)
                .clip(CircleShape)
                .background(if (state.active) c.danger else c.accent)
                .clickable(enabled = !busy, onClickLabel = if (state.active) "Stop recording" else "Start recording", onClick = onToggle)
                .clearAndSetSemantics { contentDescription = if (state.active) "Stop recording" else "Start recording" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (state.active) Icons.Rounded.Stop else Icons.Rounded.Mic,
                contentDescription = null,
                tint = c.onAccent,
                modifier = Modifier.size(52.dp),
            )
        }
        Spacer(Modifier.height(Space.m))
        if (state.active) {
            SecondaryButton(
                text = if (state.paused) "Resume" else "Pause",
                icon = if (state.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                onClick = onPause,
            )
        } else {
            Text(
                "Records on this phone, even with the screen off. Stopping transcribes it like any other note.",
                style = MaterialTheme.typography.bodyMedium,
                color = c.textSecondary,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun LivePreview(state: RecordingState) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        Text("Live transcript", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
        Spacer(Modifier.height(Space.xs))
        val text = state.partialText.trim()
        if (text.isEmpty()) {
            Text(
                if (state.active) "Listening for words..." else "The preview appears here while you record.",
                style = MaterialTheme.typography.bodyLarge,
                color = c.textSecondary,
            )
        } else {
            Text(text, style = MaterialTheme.typography.bodyLarge, color = c.textPrimary)
        }
    }
}

private fun clock(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun spoken(ms: Long): String {
    val total = ms / 1000
    val m = total / 60
    val s = total % 60
    return if (m > 0) "$m minutes $s seconds" else "$s seconds"
}

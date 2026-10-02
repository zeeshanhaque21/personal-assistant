package app.notebuddy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PersonOff
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.SpeakerPerson
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.ActionRow
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.LocalSheets
import app.notebuddy.ui.components.MessageState
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Manage the local, on-this-phone voice library: inspect remembered people, drop their voice examples or
 * forget them, or clear everything. Voiceprints are never exported or sent off the phone.
 */
@Composable
fun SpeakerLibraryScreen() {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val sheets = LocalSheets.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    val c = NoteBuddyTheme.colors
    var topPx by remember { mutableIntStateOf(0) }
    var people by remember { mutableStateOf<List<SpeakerPerson>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }

    suspend fun reload() {
        people = runCatching { services.notes.knownSpeakers() }.getOrDefault(emptyList())
        loaded = true
    }
    LaunchedEffect(Unit) { reload() }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .hazeSource(haze, zIndex = HazeLayer.CONTENT)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Space.gutter)
                .padding(top = with(density) { topPx.toDp() } + Space.m, bottom = Space.xxl),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Text(
                "Remembered voices stay on this phone. They are never sent to the transcript model or any server, and never exported.",
                style = MaterialTheme.typography.bodyMedium,
                color = c.textSecondary,
            )
            if (loaded && people.isEmpty()) {
                MessageState(
                    icon = Icons.Rounded.RecordVoiceOver,
                    title = "No remembered voices yet",
                    body = "Name a speaker in a note with \"Remember this voice\" to recognize them in future recordings.",
                )
            } else if (people.isNotEmpty()) {
                SectionLabel("People", Modifier.padding(start = Space.xxs, top = Space.xs))
                people.forEach { person ->
                    GlassCard(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.RecordVoiceOver, null, tint = c.accent, modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(Space.s))
                            Column(Modifier.weight(1f)) {
                                Text(person.name, style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                                Text(
                                    if (person.sourceCount >= 2) "${person.sourceCount} recordings, ${person.exampleCount} examples"
                                    else "${person.exampleCount} example${if (person.exampleCount == 1) "" else "s"} from 1 recording",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = c.textSecondary,
                                )
                            }
                        }
                        Spacer(Modifier.height(Space.xs))
                        ActionRow(
                            Icons.Rounded.PersonOff, "Forget this voice",
                            onClick = {
                                scope.launch {
                                    services.notes.forgetPersonVoices(person.id).fold(
                                        onSuccess = { reload(); messenger.show("Removed ${person.name}'s stored voices") },
                                        onFailure = { messenger.show(it.message ?: "Could not forget this voice") },
                                    )
                                }
                            },
                            subtitle = "Keeps the name on notes; stops recognizing the voice",
                            showChevron = false,
                        )
                        ActionRow(
                            Icons.Rounded.DeleteForever, "Forget person",
                            onClick = { sheets.show { ForgetPersonSheet(person, sheets) { scope.launch { reload() } } } },
                            color = c.danger,
                            subtitle = "Removes the name and every stored voice",
                            showChevron = false,
                        )
                    }
                }
                Spacer(Modifier.height(Space.s))
                SecondaryButton(
                    "Clear the whole voice library",
                    onClick = { sheets.show { ClearLibrarySheet(sheets) { scope.launch { reload() } } } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        GlassTopBar(
            modifier = Modifier.onSizeChanged { topPx = it.height },
            navigation = { GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onClick = { nav.pop() }) },
            title = { ScreenTitle("Remembered voices") },
        )
    }
}

@Composable
private fun ForgetPersonSheet(person: SpeakerPerson, sheets: SheetController, onDone: suspend () -> Unit) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    SheetTitle(
        "Forget ${person.name}?",
        "Their name is removed from matching notes and every stored voice example is deleted from this phone. This cannot be undone.",
    )
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        SecondaryButton(
            "Forget",
            onClick = {
                busy = true
                scope.launch {
                    services.notes.forgetPerson(person.id).fold(
                        onSuccess = { sheets.hide(); onDone(); messenger.show("Forgot ${person.name}") },
                        onFailure = { busy = false; messenger.show(it.message ?: "Could not forget this person") },
                    )
                }
            },
            enabled = !busy,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ClearLibrarySheet(sheets: SheetController, onDone: suspend () -> Unit) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    SheetTitle(
        "Clear the whole voice library?",
        "Every remembered person and voice example is deleted from this phone. Note transcripts and names already on notes are kept.",
    )
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        SecondaryButton(
            "Clear library",
            onClick = {
                busy = true
                scope.launch {
                    services.notes.clearSpeakerLibrary().fold(
                        onSuccess = { sheets.hide(); onDone(); messenger.show("Voice library cleared") },
                        onFailure = { busy = false; messenger.show(it.message ?: "Could not clear the library") },
                    )
                }
            },
            enabled = !busy,
            modifier = Modifier.weight(1f),
        )
    }
}

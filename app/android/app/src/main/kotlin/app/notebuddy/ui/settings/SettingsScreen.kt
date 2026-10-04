package app.notebuddy.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.core.llm.RemoteLlmKey
import app.notebuddy.domain.LlmBackend
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.SttEngine
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.ActionRow
import app.notebuddy.ui.components.GlassTextField
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.LocalSheets
import app.notebuddy.ui.components.Pill
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.components.SwitchRow
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.nav.Route
import app.notebuddy.ui.tabContentBottomPadding
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen() {
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    val nav = LocalNavigator.current
    var topPx by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .hazeSource(haze, zIndex = HazeLayer.CONTENT)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter)
                .padding(top = with(density) { topPx.toDp() } + Space.m, bottom = tabContentBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            SectionLabel("Processing", Modifier.padding(start = Space.xxs, top = Space.xs))
            ProcessingCard()
            SectionLabel("Assistant", Modifier.padding(start = Space.xxs, top = Space.m))
            AssistantCard()
            SectionLabel("Speech models", Modifier.padding(start = Space.xxs, top = Space.m))
            ModelsCard()
            SectionLabel("Corrections", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) {
                ActionRow(Icons.Rounded.RateReview, "Learned corrections", onClick = { nav.push(Route.LearnedCorrections) }, subtitle = "Wording the assistant learned from your reviews")
            }
            SectionLabel("Voices", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) {
                ActionRow(
                    Icons.Rounded.RecordVoiceOver,
                    "Remembered voices",
                    onClick = { nav.push(Route.SpeakerLibrary) },
                    subtitle = "People this phone can recognize; stored here only",
                )
            }
            SectionLabel("About", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) {
                ActionRow(Icons.AutoMirrored.Rounded.Article, "About and licenses", onClick = { nav.push(Route.About) }, subtitle = "Models, libraries and attributions")
            }
        }
        GlassTopBar(modifier = Modifier.onSizeChanged { topPx = it.height }, title = { ScreenTitle("Settings") })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProcessingCard() {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    val p by services.settings.processing.collectAsStateWithLifecycle()
    GlassCard(Modifier.fillMaxWidth()) {
        SwitchRow(
            "Only while charging",
            "Transcribe when the phone is plugged in. Saves battery; notes wait in the queue.",
            p.chargingOnly,
            { v -> scope.launch { services.settings.update(p.copy(chargingOnly = v)).onFailure { messenger.show(it.message ?: "Could not save") } } },
        )
        SwitchRow(
            "Free space on the device",
            "Delete each recording from the Note Buddy after it is safely on this phone.",
            p.deleteFromDeviceAfterTransfer,
            { v -> scope.launch { services.settings.update(p.copy(deleteFromDeviceAfterTransfer = v)).onFailure { messenger.show(it.message ?: "Could not save") } } },
        )
        Spacer(Modifier.height(Space.s))
        Text("Speech engine", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
        Spacer(Modifier.height(Space.xs))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            SttEngine.entries.forEach { engine ->
                // Google's file-input recognizer needs API 33; ML Kit Basic and Parakeet run on the 31 floor.
                if (engine == SttEngine.GOOGLE_ON_DEVICE && Build.VERSION.SDK_INT < 33) return@forEach
                Pill(
                    text = engineLabel(engine),
                    selected = p.sttEngine == engine,
                    onClick = { scope.launch { services.settings.update(p.copy(sttEngine = engine)).onFailure { messenger.show(it.message ?: "Could not save") } } },
                )
            }
        }
        Text(
            "Speaker labels are added the same way whichever engine hears the words.",
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
        )
    }
}

private fun engineLabel(engine: SttEngine): String = when (engine) {
    SttEngine.PARAKEET -> "Parakeet, offline"
    SttEngine.GOOGLE_ON_DEVICE -> "Google on-device (Android 13+)"
    SttEngine.MLKIT_BASIC -> "ML Kit basic"
}

/**
 * Plan Q3/Q15: which model answers, and where the remote one lives. The API key is written straight to the
 * Keystore-backed secret store, never to the settings file.
 */
@Composable
private fun AssistantCard() {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val p by services.settings.processing.collectAsStateWithLifecycle()
    var url by remember(p.remoteLlmUrl) { mutableStateOf(p.remoteLlmUrl) }
    var model by remember(p.remoteLlmModel) { mutableStateOf(p.remoteLlmModel) }
    var key by remember { mutableStateOf(runCatching { RemoteLlmKey.load(context) }.getOrDefault("")) }
    var saving by remember { mutableStateOf(false) }
    val c = NoteBuddyTheme.colors

    fun save(updated: app.notebuddy.domain.ProcessingSettings) {
        scope.launch {
            services.settings.update(updated).onFailure { messenger.show(it.message ?: "Could not save") }
        }
    }

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Space.m)) {
            Text("Answer with", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                Pill("On this phone", p.llmBackend == LlmBackend.ON_DEVICE, { save(p.copy(llmBackend = LlmBackend.ON_DEVICE)) }, Modifier.weight(1f))
                Pill("Remote", p.llmBackend == LlmBackend.REMOTE, { save(p.copy(llmBackend = LlmBackend.REMOTE)) }, Modifier.weight(1f))
                Pill("Auto", p.llmBackend == LlmBackend.AUTO, { save(p.copy(llmBackend = LlmBackend.AUTO)) }, Modifier.weight(1f))
            }
            Text(
                "On this phone keeps transcripts private. Auto falls back to the remote model when the on-device one is missing.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
            )
            Spacer(Modifier.height(Space.m))
            GlassTextField(url, { url = it }, "Remote base URL", placeholder = "https://host/v1", keyboardType = KeyboardType.Uri)
            Spacer(Modifier.height(Space.s))
            GlassTextField(model, { model = it }, "Remote model", placeholder = "llamacpp/qwen38-flash-next-iq3xxs")
            Spacer(Modifier.height(Space.s))
            GlassTextField(key, { key = it }, "API key (optional)", password = true, supporting = "Stored encrypted on this phone.")
            Spacer(Modifier.height(Space.m))
            SecondaryButton(
                "Save remote settings",
                loading = saving,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    saving = true
                    scope.launch {
                        services.settings.update(p.copy(remoteLlmUrl = url.trim(), remoteLlmModel = model.trim()))
                            .onFailure { messenger.show(it.message ?: "Could not save") }
                        runCatching { RemoteLlmKey.save(context, key) }
                            .onFailure { messenger.show(it.message ?: "Could not store the key") }
                        saving = false
                        messenger.show("Saved")
                    }
                },
            )
        }
    }
}

@Composable
private fun ModelsCard() {
    val services = LocalServices.current
    val sheets = LocalSheets.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val models by services.models.models.collectAsStateWithLifecycle()
    val allReady by services.models.allReady.collectAsStateWithLifecycle()
    val busy = models.any { it.state == ModelState.DOWNLOADING || it.state == ModelState.VERIFYING }
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        if (models.isEmpty()) {
            Text("No model information yet.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        } else {
            ModelRows(models, onDelete = { m ->
                sheets.show {
                    SheetTitle("Delete ${m.displayName}?", "Frees ${app.notebuddy.ui.Format.bytes(m.sizeBytes)}. New notes wait in the queue until you download it again.")
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
                        SecondaryButton("Delete", contentColor = c.danger, onClick = {
                            sheets.hide()
                            scope.launch { services.models.delete(m.id).onFailure { messenger.show(it.message ?: "Could not delete") } }
                        }, modifier = Modifier.weight(1f))
                    }
                }
            })
        }
        Spacer(Modifier.height(Space.l))
        when {
            busy -> SecondaryButton("Cancel download", onClick = { scope.launch { services.models.cancel() } }, modifier = Modifier.fillMaxWidth())
            allReady -> SecondaryButton("Re-download models", onClick = { scope.launch { services.models.downloadAll() } }, modifier = Modifier.fillMaxWidth())
            else -> PrimaryButton("Download models", onClick = { scope.launch { services.models.downloadAll() } }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun SettingsHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, color = NoteBuddyTheme.colors.textPrimary, modifier = Modifier.semantics { heading() })
}

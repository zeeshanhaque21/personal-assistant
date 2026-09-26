package app.amarnote.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amarnote.domain.ModelState
import app.amarnote.ui.LocalServices
import app.amarnote.ui.components.ActionRow
import app.amarnote.ui.components.GlassTopBar
import app.amarnote.ui.components.LocalMessenger
import app.amarnote.ui.components.LocalSheets
import app.amarnote.ui.components.PrimaryButton
import app.amarnote.ui.components.ScreenTitle
import app.amarnote.ui.components.SecondaryButton
import app.amarnote.ui.components.SectionLabel
import app.amarnote.ui.components.SheetTitle
import app.amarnote.ui.components.SwitchRow
import app.amarnote.ui.glass.GlassCard
import app.amarnote.ui.glass.HazeLayer
import app.amarnote.ui.glass.LocalHazeState
import app.amarnote.ui.nav.LocalNavigator
import app.amarnote.ui.nav.Route
import app.amarnote.ui.tabContentBottomPadding
import app.amarnote.ui.theme.AmarTheme
import app.amarnote.ui.theme.Space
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
            SectionLabel("Speech models", Modifier.padding(start = Space.xxs, top = Space.m))
            ModelsCard()
            SectionLabel("About", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) {
                ActionRow(Icons.AutoMirrored.Rounded.Article, "About and licenses", onClick = { nav.push(Route.About) }, subtitle = "Models, libraries and attributions")
            }
        }
        GlassTopBar(modifier = Modifier.onSizeChanged { topPx = it.height }, title = { ScreenTitle("Settings") })
    }
}

@Composable
private fun ProcessingCard() {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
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
    val c = AmarTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        if (models.isEmpty()) {
            Text("No model information yet.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        } else {
            ModelRows(models, onDelete = { m ->
                sheets.show {
                    SheetTitle("Delete ${m.displayName}?", "Frees ${app.amarnote.ui.Format.bytes(m.sizeBytes)}. New notes wait in the queue until you download it again.")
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
    Text(text, style = MaterialTheme.typography.titleMedium, color = AmarTheme.colors.textPrimary, modifier = Modifier.semantics { heading() })
}

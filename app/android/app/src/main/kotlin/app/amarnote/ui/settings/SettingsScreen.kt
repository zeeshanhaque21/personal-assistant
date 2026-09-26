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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.amarnote.domain.ModelState
import app.amarnote.ui.LocalServices
import app.amarnote.ui.components.ActionRow
import app.amarnote.ui.components.GlassTextField
import app.amarnote.ui.components.GlassTopBar
import app.amarnote.ui.components.LocalMessenger
import app.amarnote.ui.components.LocalSheets
import app.amarnote.ui.components.PrimaryButton
import app.amarnote.ui.components.QuietButton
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
            SectionLabel("GitHub sync", Modifier.padding(start = Space.xxs, top = Space.xs))
            GitHubCard()
            SectionLabel("Processing", Modifier.padding(start = Space.xxs, top = Space.m))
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
private fun GitHubCard() {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = AmarTheme.colors
    val settings by services.sync.settings.collectAsStateWithLifecycle()
    var repo by rememberSaveable { mutableStateOf(settings.githubRepo.orEmpty()) }
    var branch by rememberSaveable { mutableStateOf(settings.branch) }
    var folder by rememberSaveable { mutableStateOf(settings.folder) }
    var token by rememberSaveable { mutableStateOf("") }
    var autoSync by rememberSaveable { mutableStateOf(settings.autoSync) }
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Result<String>?>(null) }
    LaunchedEffect(settings) {
        if (!saving) {
            autoSync = settings.autoSync
        }
    }
    val repoValid = repo.isBlank() || Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(repo.trim())
    val dirty = repo.trim() != settings.githubRepo.orEmpty() || branch.trim() != settings.branch || folder.trim() != settings.folder ||
        token.isNotEmpty() || autoSync != settings.autoSync

    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val on = settings.githubRepo != null && settings.tokenConfigured
            Icon(if (on) Icons.Rounded.CheckCircle else Icons.Rounded.Key, null, tint = if (on) c.success else c.textSecondary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Space.xs))
            Text(
                if (on) "Syncing to ${settings.githubRepo}" else "Not set up. Notes stay on this phone.",
                style = MaterialTheme.typography.titleSmall,
                color = c.textPrimary,
            )
        }
        Spacer(Modifier.height(Space.xs))
        Text(
            "Each ready note becomes a Markdown file in your repo, ready for Obsidian. This is the only thing that ever leaves the phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = c.textSecondary,
        )
        Spacer(Modifier.height(Space.l))
        GlassTextField(
            repo, { repo = it; testResult = null }, label = "Repository",
            placeholder = "owner/vault",
            keyboardType = KeyboardType.Uri,
            isError = !repoValid,
            supporting = if (!repoValid) "Use the form owner/name" else null,
        )
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            GlassTextField(branch, { branch = it }, label = "Branch", placeholder = "main", keyboardType = KeyboardType.Uri, modifier = Modifier.weight(1f))
            GlassTextField(folder, { folder = it }, label = "Folder", placeholder = "VoiceNotes", keyboardType = KeyboardType.Uri, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(Space.m))
        GlassTextField(
            token, { token = it; testResult = null }, label = "Personal access token",
            placeholder = if (settings.tokenConfigured) "Saved. Type to replace" else "github_pat_...",
            password = true,
            imeAction = ImeAction.Done,
            supporting = "Fine-grained token with Contents read and write on this repo only. Stored encrypted on this phone.",
        )
        if (settings.tokenConfigured) {
            QuietButton("Remove saved token", color = c.danger, alignStart = true, onClick = {
                scope.launch {
                    services.sync.clearToken().fold(
                        onSuccess = { messenger.show("Token removed. Sync is paused.") },
                        onFailure = { messenger.show(it.message ?: "Could not remove the token") },
                    )
                }
            })
        } else {
            Spacer(Modifier.height(Space.xs))
        }
        SwitchRow("Sync automatically", "Push each note as soon as it is ready", autoSync, { autoSync = it })
        Spacer(Modifier.height(Space.m))
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            SecondaryButton(
                "Test",
                loading = testing,
                enabled = settings.githubRepo != null && settings.tokenConfigured && !dirty,
                onClick = {
                    scope.launch {
                        testing = true
                        testResult = services.sync.test()
                        testing = false
                    }
                },
                modifier = Modifier.weight(1f),
            )
            PrimaryButton(
                "Save",
                loading = saving,
                enabled = dirty && repoValid && repo.isNotBlank(),
                onClick = {
                    scope.launch {
                        saving = true
                        services.sync.configure(
                            repo = repo.trim(),
                            branch = branch.trim().ifEmpty { "main" },
                            folder = folder.trim().trim('/'),
                            token = token.ifEmpty { null },
                            autoSync = autoSync,
                        ).fold(
                            onSuccess = {
                                token = ""
                                messenger.show("Sync settings saved")
                            },
                            onFailure = { messenger.show(it.message ?: "Could not save") },
                        )
                        saving = false
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
        testResult?.let { r ->
            Spacer(Modifier.height(Space.s))
            Row(verticalAlignment = Alignment.Top, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Icon(
                    if (r.isSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                    null,
                    tint = if (r.isSuccess) c.success else c.danger,
                    modifier = Modifier.size(18.dp).padding(top = 2.dp),
                )
                Spacer(Modifier.width(Space.xs))
                Text(
                    r.fold({ "Connected. $it" }, { it.message ?: "Could not reach the repo" }),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (r.isSuccess) c.textPrimary else c.danger,
                )
            }
        }
        if (dirty && settings.githubRepo != null) {
            Spacer(Modifier.height(Space.xs))
            Text("Save to test the new settings.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
        }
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
            "Delete each recording from the Amar Note after it is safely on this phone.",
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

package app.notebuddy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.LearnedCorrection
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.GlassTextField
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.tabContentBottomPadding
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Plan Q26: the corrections the assistant learned from approved reviews. Nothing is stored without an explicit
 * per-change approval, so this screen is the full ledger: rename a learned replacement, or forget an entry.
 * Forgetting drops the vocabulary only; the notes it came from are never touched. Deleted notes also drop their
 * evidence here, which is why an entry can disappear without the user acting on this screen.
 */
@Composable
fun LearnedCorrectionsScreen() {
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    var topPx by remember { mutableStateOf(0) }
    val entries = remember { MutableStateFlow<List<LearnedCorrection>>(emptyList()) }
    val list by entries.collectAsStateWithLifecycle()
    var loading by remember { mutableStateOf(true) }

    suspend fun reload() {
        entries.value = services.notes.learnedCorrections()
    }

    LaunchedEffect(Unit) {
        reload()
        loading = false
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .hazeSource(haze, zIndex = HazeLayer.CONTENT)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter)
                .padding(top = with(density) { topPx.toDp() } + Space.m, bottom = tabContentBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            SectionLabel("Learned corrections", Modifier.padding(start = Space.xxs, top = Space.xs))
            Text(
                "These are the wording changes you approved during review. The assistant uses them only as hints for people you have confirmed, never as blind substitutions.",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
                modifier = Modifier.padding(start = Space.xxs, end = Space.xxs),
            )
            when {
                loading -> Unit
                list.isEmpty() -> GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Space.m)) {
                        Text("Nothing learned yet", style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
                        Spacer(Modifier.height(Space.xxs))
                        Text(
                            "Approve corrections during a note review and they will appear here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.textSecondary,
                        )
                    }
                }
                else -> list.forEach { entry ->
                    LearnedCorrectionRow(
                        entry = entry,
                        onEdit = { replacement ->
                            scope.launch {
                                services.notes.editLearnedCorrection(entry.id, replacement).fold(
                                    onSuccess = { messenger.show("Updated"); reload() },
                                    onFailure = { messenger.show(it.message ?: "Could not update") },
                                )
                            }
                        },
                        onForget = {
                            scope.launch {
                                services.notes.forgetCorrection(entry.id).fold(
                                    onSuccess = { messenger.show("Forgotten"); reload() },
                                    onFailure = { messenger.show(it.message ?: "Could not forget") },
                                )
                            }
                        },
                    )
                }
            }
        }
        GlassTopBar(modifier = Modifier.onSizeChanged { topPx = it.height }, title = { ScreenTitle("Learned corrections") })
    }
}

@Composable
private fun LearnedCorrectionRow(
    entry: LearnedCorrection,
    onEdit: (String) -> Unit,
    onForget: () -> Unit,
) {
    val c = NoteBuddyTheme.colors
    var editing by remember(entry.id) { mutableStateOf(false) }
    var draft by remember(entry.id) { mutableStateOf(entry.replacement) }

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Space.m)) {
            if (editing) {
                GlassTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = "Replacement for \"${entry.original}\"",
                    onIme = { if (draft.isNotBlank()) onEdit(draft.trim()) },
                    imeAction = ImeAction.Done,
                )
                Spacer(Modifier.height(Space.s))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    PrimaryButton(
                        "Save",
                        icon = Icons.Rounded.Check,
                        enabled = draft.isNotBlank(),
                        onClick = { onEdit(draft.trim()); editing = false },
                        modifier = Modifier.weight(1f),
                    )
                    GlassIconButton(Icons.Rounded.Close, "Cancel edit", onClick = { draft = entry.replacement; editing = false })
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.original, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
                        Spacer(Modifier.height(2.dp))
                        Text(entry.replacement, style = MaterialTheme.typography.bodyLarge, color = c.accent)
                    }
                    GlassIconButton(Icons.Rounded.Edit, "Edit learned replacement for ${entry.original}", onClick = { editing = true })
                    Spacer(Modifier.width(Space.xs))
                    GlassIconButton(
                        Icons.Rounded.DeleteOutline,
                        "Forget correction ${entry.original}",
                        onClick = onForget,
                        tint = c.danger,
                    )
                }
            }
        }
    }
}

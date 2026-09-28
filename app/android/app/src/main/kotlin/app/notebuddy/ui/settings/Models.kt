package app.notebuddy.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.ModelStatus
import app.notebuddy.ui.Format
import app.notebuddy.ui.components.NoteBuddyProgressBar
import app.notebuddy.ui.components.Divider
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.NumericStyle
import app.notebuddy.ui.theme.Space

fun ModelStatus.stateLabel(): String = when (state) {
    ModelState.MISSING -> "Not downloaded"
    ModelState.DOWNLOADING -> "Downloading ${((progress ?: 0f) * 100).toInt()}%"
    ModelState.VERIFYING -> "Verifying"
    ModelState.READY -> "Ready"
    ModelState.FAILED -> error ?: "Download failed"
}

/** One row per model: purpose, size, state and progress. [onDelete] shows a delete button on ready models. */
@Composable
fun ModelRows(models: List<ModelStatus>, onDelete: ((ModelStatus) -> Unit)? = null) {
    val c = NoteBuddyTheme.colors
    Column {
        models.forEachIndexed { i, m ->
            if (i > 0) Divider(Modifier.padding(vertical = Space.s))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
                Icon(
                    if (i == 0) Icons.Rounded.GraphicEq else Icons.Rounded.RecordVoiceOver,
                    null,
                    tint = c.textSecondary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(Space.m))
                Column(Modifier.weight(1f)) {
                    Text(m.displayName, style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
                    Text("${m.purpose} · ${Format.bytes(m.sizeBytes)}", style = MaterialTheme.typography.bodySmall.merge(NumericStyle), color = c.textSecondary)
                    Spacer(Modifier.height(2.dp))
                    val stateColor = when (m.state) {
                        ModelState.READY -> c.success
                        ModelState.FAILED -> c.danger
                        ModelState.MISSING -> c.textSecondary
                        else -> c.accent
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        when (m.state) {
                            ModelState.READY -> Icon(Icons.Rounded.CheckCircle, null, tint = stateColor, modifier = Modifier.size(14.dp))
                            ModelState.FAILED -> Icon(Icons.Rounded.ErrorOutline, null, tint = stateColor, modifier = Modifier.size(14.dp))
                            else -> {}
                        }
                        if (m.state == ModelState.READY || m.state == ModelState.FAILED) Spacer(Modifier.width(4.dp))
                        Text(m.stateLabel(), style = MaterialTheme.typography.labelMedium.merge(NumericStyle), color = stateColor)
                    }
                }
                if (onDelete != null && m.state == ModelState.READY) {
                    IconButton(onClick = { onDelete(m) }, modifier = Modifier.semantics { contentDescription = "Delete ${m.displayName}" }) {
                        Icon(Icons.Rounded.DeleteOutline, null, tint = c.textSecondary)
                    }
                }
            }
            if (m.state == ModelState.DOWNLOADING || m.state == ModelState.VERIFYING) {
                Spacer(Modifier.height(Space.s))
                NoteBuddyProgressBar(if (m.state == ModelState.VERIFYING) null else m.progress, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

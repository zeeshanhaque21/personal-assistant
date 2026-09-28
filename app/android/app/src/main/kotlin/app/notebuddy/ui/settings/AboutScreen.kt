package app.notebuddy.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.notebuddy.BuildConfig
import app.notebuddy.ui.components.Divider
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.MessageState
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SectionLabel
import app.notebuddy.ui.device.DeviceGlyph
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Radius
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource

private data class Attribution(val name: String, val license: String, val by: String, val note: String?, val url: String)

private val Models = listOf(
    Attribution(
        "Parakeet TDT 0.6B v3", "CC-BY-4.0", "NVIDIA",
        "Speech recognition. Used as an int8 ONNX export for sherpa-onnx; quantized from the original weights. Attribution required by CC BY 4.0.",
        "https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3",
    ),
    Attribution(
        "Nemotron-3-Diarization", "OpenMDW-1.1", "NVIDIA",
        "Speaker labeling. Runs as a LiteRT FP16 model on the phone GPU.",
        "https://huggingface.co/nvidia/Nemotron-3-Diarization",
    ),
)

private val Libraries = listOf(
    Attribution("sherpa-onnx", "Apache-2.0", "k2-fsa / Next-gen Kaldi", "On-device speech recognition runtime.", "https://github.com/k2-fsa/sherpa-onnx"),
    Attribution("LiteRT", "Apache-2.0", "Google", "On-device ML runtime used for speaker labeling.", "https://ai.google.dev/edge/litert"),
    Attribution("Jetpack Compose, Material 3, AndroidX", "Apache-2.0", "The Android Open Source Project", null, "https://developer.android.com/jetpack/androidx"),
    Attribution("Material Symbols (Compose icons)", "Apache-2.0", "Google", null, "https://fonts.google.com/icons"),
    Attribution("Haze", "Apache-2.0", "Chris Banes and contributors", "Backdrop blur for the glass surfaces.", "https://github.com/chrisbanes/haze"),
    Attribution("Kotlin and kotlinx.coroutines", "Apache-2.0", "JetBrains", null, "https://github.com/Kotlin/kotlinx.coroutines"),
    Attribution("Manrope typeface", "OFL-1.1", "The Manrope Project Authors", "Bundled font, under the SIL Open Font License 1.1.", "https://github.com/sharanda/manrope"),
)

@Composable
fun AboutScreen() {
    val nav = LocalNavigator.current
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    var topPx by remember { mutableIntStateOf(0) }
    val c = NoteBuddyTheme.colors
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
            GlassCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceGlyph(Modifier.size(width = 44.dp, height = 60.dp))
                    Spacer(Modifier.width(Space.l))
                    Column {
                        Text("Note Buddy companion", style = MaterialTheme.typography.titleLarge, color = c.textPrimary)
                        Text(
                            "Version ${BuildConfig.VERSION_NAME}" + if (BuildConfig.FLAVOR == "demo") " · demo data" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.textSecondary,
                        )
                    }
                }
                Spacer(Modifier.height(Space.m))
                Text(
                    "Recordings are transcribed and labeled on this phone. Notes are stored only on this phone and nothing is sent to a cloud service. The only internet traffic is the one-time model download.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = c.textPrimary,
                )
            }
            SectionLabel("Models", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) { AttributionList(Models) }
            SectionLabel("Open source", Modifier.padding(start = Space.xxs, top = Space.m))
            GlassCard(Modifier.fillMaxWidth()) { AttributionList(Libraries) }
        }
        GlassTopBar(
            modifier = Modifier.onSizeChanged { topPx = it.height },
            navigation = { GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onClick = { nav.pop() }) },
            title = { ScreenTitle("About") },
        )
    }
}

@Composable
private fun AttributionList(items: List<Attribution>) {
    val c = NoteBuddyTheme.colors
    val context = LocalContext.current
    val messenger = LocalMessenger.current
    items.forEachIndexed { i, a ->
        if (i > 0) Divider(Modifier.padding(vertical = Space.xs))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.s))
                .clickable(role = Role.Button, onClickLabel = "Open ${a.name} website") {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)))
                    } catch (e: ActivityNotFoundException) {
                        messenger.show("No app can open this link")
                    }
                }
                .heightIn(min = 48.dp)
                .padding(vertical = Space.xs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(a.name, style = MaterialTheme.typography.titleSmall, color = c.textPrimary, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = c.textSecondary, modifier = Modifier.size(16.dp))
            }
            Text("${a.license} · ${a.by}", style = MaterialTheme.typography.labelMedium, color = c.accent)
            if (a.note != null) Text(a.note, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        }
    }
}

/** Shown when the services could not start (for example, the live engine is not built yet). */
@Composable
fun EngineUnavailableScreen(error: Throwable, onRetry: () -> Unit) {
    val c = NoteBuddyTheme.colors
    Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(Space.gutter), contentAlignment = Alignment.Center) {
        GlassCard(Modifier.fillMaxWidth()) {
            MessageState(
                icon = Icons.Rounded.CloudOff,
                title = "The engine is not ready",
                body = "Note Buddy could not start its transcription engine on this phone. Your recordings are safe on the device.",
                tint = c.warning,
            ) {
                PrimaryButton("Try again", onClick = onRetry, icon = Icons.Rounded.Refresh)
            }
            Text("Details", style = MaterialTheme.typography.labelLarge, color = c.textSecondary)
            Spacer(Modifier.height(Space.xxs))
            Text(
                "${error::class.java.simpleName}: ${error.message ?: "no message"}",
                style = MaterialTheme.typography.bodySmall,
                color = c.textSecondary,
            )
        }
    }
}

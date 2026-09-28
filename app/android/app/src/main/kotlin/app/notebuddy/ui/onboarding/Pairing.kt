package app.notebuddy.ui.onboarding

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.DiscoveredDevice
import app.notebuddy.domain.PairingStep
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.device.DeviceGlyph
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch

private val BluetoothPermissions = setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

/** Standalone pairing (from Home or Device when nothing is paired). */
@Composable
fun PairScreen(onDone: () -> Unit) {
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    var topPx by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .hazeSource(haze, zIndex = HazeLayer.CONTENT)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter)
                .navigationBarsPadding()
                .padding(top = with(density) { topPx.toDp() } + Space.m, bottom = Space.xxxl),
        ) {
            PairContent(onPaired = onDone)
        }
        GlassTopBar(
            modifier = Modifier.onSizeChanged { topPx = it.height },
            navigation = { GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onClick = onDone) },
            title = { ScreenTitle("Pair") },
        )
    }
}

/**
 * Scan, pick, bond. The device shows a 6-digit passkey and Android shows its own dialog to type it,
 * so while bonding this screen only explains what to do.
 */
@Composable
fun PairContent(onPaired: () -> Unit, modifier: Modifier = Modifier) {
    val services = LocalServices.current
    val scope = rememberCoroutineScope()
    val missing by services.device.missingPermissions.collectAsStateWithLifecycle()
    val pairing by services.device.pairing.collectAsStateWithLifecycle()
    val discovered by services.device.discovered.collectAsStateWithLifecycle()
    val needsBluetooth = missing.any { it in BluetoothPermissions }

    Column(modifier.fillMaxWidth()) {
        if (needsBluetooth) {
            BluetoothPermissionCard()
            return@Column
        }
        DisposableEffect(Unit) {
            scope.launch { services.device.startScan() }
            // The composition scope is already cancelled here; NonCancellable lets stopScan still run.
            onDispose { scope.launch(NonCancellable) { services.device.stopScan() } }
        }
        AnimatedContent(
            targetState = pairing.step,
            transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(150)) },
            label = "pair-step",
        ) { step ->
            when (step) {
                PairingStep.IDLE -> ScanList(discovered, onPick = { d -> scope.launch { services.device.pair(d.address) } })
                PairingStep.CONNECTING -> BusyCard("Connecting to ${pairing.deviceName ?: "your Note Buddy"}", "Keep the device close to the phone.")
                PairingStep.AWAITING_PASSKEY -> PasskeyCard(pairing.deviceName)
                PairingStep.BONDED, PairingStep.FETCHING_TOKEN -> BusyCard("Securing the link", "Exchanging keys so only this phone can talk to it.")
                PairingStep.DONE -> DoneCard(pairing.deviceName, onPaired)
                PairingStep.FAILED -> FailedCard(pairing.error, onRetry = { scope.launch { services.device.startScan() } })
            }
        }
    }
}

@Composable
private fun ScanList(devices: List<DiscoveredDevice>, onPick: (DiscoveredDevice) -> Unit) {
    val c = NoteBuddyTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        GlassCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Radar(Modifier.size(56.dp))
                Spacer(Modifier.width(Space.m))
                Column(Modifier.weight(1f)) {
                    Text("Looking for nearby Note Buddies", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                    Text("A new Note Buddy is ready to pair for 3 minutes after it turns on.", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
                }
            }
        }
        Text(
            "Not showing up? On the device, press PWR to open the menu, PWR 3 times to Settings, REC, PWR 3 times to Phone, REC, then REC on Pair.",
            style = MaterialTheme.typography.bodySmall,
            color = c.textSecondary,
            modifier = Modifier.padding(horizontal = Space.xxs),
        )
        devices.sortedByDescending { it.pairingMode }.forEach { d ->
            GlassCard(Modifier.fillMaxWidth(), onClick = { onPick(d) }, onClickLabel = "Pair with ${d.name}", contentPadding = PaddingValues(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceGlyph(Modifier.size(width = 32.dp, height = 44.dp), lit = d.pairingMode)
                    Spacer(Modifier.width(Space.m))
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                        Text(
                            if (d.pairingMode) "Ready to pair" else "Not in pairing mode",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (d.pairingMode) c.success else c.textSecondary,
                        )
                    }
                    SignalBars(d.rssi)
                }
            }
        }
    }
}

@Composable
private fun SignalBars(rssi: Int) {
    val c = NoteBuddyTheme.colors
    val level = when {
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -80 -> 2
        else -> 1
    }
    Canvas(Modifier.size(24.dp).semantics { this.contentDescription = "Signal $level of 4" }) {
        val bw = size.width / 7f
        for (i in 0 until 4) {
            val h = size.height * (0.3f + 0.7f * (i + 1) / 4f)
            drawRoundRect(
                color = if (i < level) c.textPrimary else c.textSecondary.copy(alpha = 0.3f),
                topLeft = androidx.compose.ui.geometry.Offset(i * bw * 2f, size.height - h),
                size = androidx.compose.ui.geometry.Size(bw, h),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(bw / 2f),
            )
        }
    }
}

@Composable
private fun Radar(modifier: Modifier) {
    val c = NoteBuddyTheme.colors
    val t = if (NoteBuddyTheme.reduceMotion) {
        0.5f
    } else {
        val tr = rememberInfiniteTransition(label = "radar")
        val v by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Restart), label = "radar-t")
        v
    }
    Canvas(modifier) {
        val r = size.minDimension / 2f
        for (k in 0 until 2) {
            val p = (t + k * 0.5f) % 1f
            drawCircle(c.accent.copy(alpha = (1f - p) * 0.6f), radius = r * (0.35f + 0.65f * p), style = Stroke(2.dp.toPx()))
        }
        drawCircle(c.accent, radius = r * 0.28f)
    }
}

@Composable
private fun BusyCard(title: String, body: String) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp, color = c.accent)
            Spacer(Modifier.width(Space.m))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
            }
        }
    }
}

@Composable
private fun PasskeyCard(name: String?) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (c.isDark) androidx.compose.ui.graphics.Color(0xFFD9DBD2) else androidx.compose.ui.graphics.Color(0xFFE4E5DC))
                    .padding(horizontal = Space.xl, vertical = Space.l),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("PAIRING CODE", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF3A3C40))
                    Spacer(Modifier.height(Space.xxs))
                    Text("• • •  • • •", style = MaterialTheme.typography.headlineMedium, color = androidx.compose.ui.graphics.Color(0xFF1B1D22))
                }
            }
        }
        Spacer(Modifier.height(Space.l))
        Text("Enter the code shown on your Note Buddy", style = MaterialTheme.typography.titleLarge, color = c.textPrimary, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(Space.xs))
        Text(
            "Android is asking for a 6-digit code. Type the number on ${name ?: "the device"}'s screen, then tap Pair. The code is new every time.",
            style = MaterialTheme.typography.bodyLarge,
            color = c.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Space.m))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Lock, null, tint = c.textSecondary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(Space.xxs))
            Text("Encrypted with Bluetooth LE Secure Connections", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
        }
    }
}

@Composable
private fun DoneCard(name: String?, onContinue: () -> Unit) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.CheckCircle, null, tint = c.success, modifier = Modifier.size(56.dp))
            Spacer(Modifier.height(Space.s))
            Text("Paired with ${name ?: "your Note Buddy"}", style = MaterialTheme.typography.titleLarge, color = c.textPrimary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(Space.xs))
            Text("They will find each other automatically from now on.", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(Space.xl))
            PrimaryButton("Continue", onClick = onContinue, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun FailedCard(error: String?, onRetry: () -> Unit) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.ErrorOutline, null, tint = c.danger, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(Space.s))
            Text("Pairing did not finish", style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
        }
        Spacer(Modifier.height(Space.xs))
        Text(error ?: "The code may not have matched, or the device went out of range.", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
        Spacer(Modifier.height(Space.l))
        PrimaryButton("Try again", onClick = onRetry, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun BluetoothPermissionCard() {
    val services = LocalServices.current
    val context = LocalContext.current
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true
        services.device.onPermissionsChanged()
    }
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        PermissionRow(Icons.Rounded.Bluetooth, "Nearby devices", "Needed to find your Note Buddy and connect to it. Used for nothing else.", granted = false)
        Spacer(Modifier.height(Space.l))
        PrimaryButton("Allow Bluetooth", onClick = { launcher.launch(BluetoothPermissions.toTypedArray()) }, modifier = Modifier.fillMaxWidth())
        if (asked) {
            Spacer(Modifier.height(Space.xs))
            Text("If Android no longer asks, allow Nearby devices in app settings.", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
            QuietButton("Open app settings", alignStart = true, onClick = {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            })
        }
    }
}

@Composable
fun PermissionRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String, granted: Boolean) {
    val c = NoteBuddyTheme.colors
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = c.accent, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
                if (granted) Icon(Icons.Rounded.CheckCircle, "Allowed", tint = c.success, modifier = Modifier.size(22.dp))
            }
            Text(body, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        }
    }
}

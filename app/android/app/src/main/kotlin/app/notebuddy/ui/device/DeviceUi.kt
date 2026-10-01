package app.notebuddy.ui.device

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Battery0Bar
import androidx.compose.material.icons.rounded.Battery2Bar
import androidx.compose.material.icons.rounded.Battery4Bar
import androidx.compose.material.icons.rounded.Battery6Bar
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.BatteryUnknown
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.notebuddy.domain.DeviceState
import app.notebuddy.domain.DeviceMode
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.WifiState
import app.notebuddy.ui.Format
import app.notebuddy.ui.theme.NoteBuddyColors
import app.notebuddy.ui.theme.NoteBuddyTheme

fun DeviceState.linkLabel(): String = when (link) {
    LinkState.UNPAIRED -> "Not paired"
    LinkState.SEARCHING -> "Looking for device"
    LinkState.BLE_CONNECTED -> "Connected"
    LinkState.TRANSFERRING -> "Receiving notes"
    LinkState.IDLE -> if (mode == DeviceMode.STANDBY) "Standby, wakes for sync" else "Paired, link idle"
    LinkState.OFFLINE -> if (mode == DeviceMode.STANDBY) "Standby, wake to connect" else "Offline, seen ${Format.ago(lastSeen).lowercase()}"
}

fun LinkState.color(c: NoteBuddyColors): Color = when (this) {
    LinkState.BLE_CONNECTED, LinkState.TRANSFERRING -> c.success
    LinkState.IDLE -> c.info
    LinkState.SEARCHING -> c.warning
    LinkState.OFFLINE, LinkState.UNPAIRED -> c.neutralChip
}

/**
 * The device keeps Wi-Fi off between syncs to save battery, so "down" is its normal state. Null means the phone is
 * not connected and does not know; with a known network that is still standby, not "not set up".
 */
fun WifiState?.label(ssid: String?): String = when (this) {
    WifiState.UP -> "Connected"
    WifiState.CONNECTING -> "Connecting"
    WifiState.DOWN -> "Standby"
    WifiState.UNCONFIGURED -> "Not set up"
    null -> if (ssid != null) "Standby" else "Unknown"
}

fun batteryIcon(pct: Int?, charging: Boolean?): ImageVector = when {
    pct == null -> Icons.Rounded.BatteryUnknown
    charging == true -> Icons.Rounded.BatteryChargingFull
    pct >= 90 -> Icons.Rounded.BatteryFull
    pct >= 60 -> Icons.Rounded.Battery6Bar
    pct >= 35 -> Icons.Rounded.Battery4Bar
    pct >= 12 -> Icons.Rounded.Battery2Bar
    else -> Icons.Rounded.Battery0Bar
}

fun batteryColor(pct: Int?, c: NoteBuddyColors): Color = when {
    pct == null -> c.textSecondary
    pct < 15 -> c.danger
    pct < 30 -> c.warning
    else -> c.textPrimary
}

/** Pulsing "Recording" pill shown whenever the device is capturing audio. */
@Composable
fun RecordingPill(modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val alpha = if (NoteBuddyTheme.reduceMotion) {
        1f
    } else {
        val t = rememberInfiniteTransition(label = "rec")
        val a by t.animateFloat(1f, 0.3f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "rec-a")
        a
    }
    Row(
        modifier
            .clip(CircleShape)
            .background(c.danger.copy(alpha = 0.16f))
            .heightIn(min = 26.dp)
            .padding(horizontal = 10.dp, vertical = 3.dp)
            .semantics { contentDescription = "Recording now" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(8.dp).graphicsLayer { this.alpha = alpha }) { drawCircle(c.danger) }
        Text("Recording", style = MaterialTheme.typography.labelMedium, color = c.danger)
    }
}

/**
 * The Note Buddy itself: a small e-paper slab with a round button, drawn so it reads at any size.
 * [screenText] is shown on the e-paper panel (for example the pairing code prompt).
 */
@Composable
fun DeviceGlyph(modifier: Modifier = Modifier, lit: Boolean = true) {
    val c = NoteBuddyTheme.colors
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val body = if (c.isDark) Color(0xFF2A2E3D) else Color(0xFFFDFDFE)
        val edge = if (c.isDark) Color.White.copy(alpha = 0.22f) else Color(0xFF11131B).copy(alpha = 0.14f)
        val paper = if (c.isDark) Color(0xFFD9DBD2) else Color(0xFFE4E5DC)
        val ink = Color(0xFF1B1D22)
        val r = w * 0.16f
        drawRoundRect(body, cornerRadius = CornerRadius(r, r))
        drawRoundRect(edge, cornerRadius = CornerRadius(r, r), style = Stroke(width = 1.dp.toPx()))
        val pad = w * 0.12f
        val screenH = h * 0.56f
        drawRoundRect(paper, topLeft = Offset(pad, pad), size = Size(w - pad * 2, screenH), cornerRadius = CornerRadius(r * 0.35f, r * 0.35f))
        // Ink: a tiny waveform on the e-paper panel.
        val bars = 9
        val bw = (w - pad * 4) / (bars * 2f)
        val midY = pad + screenH / 2f
        val heights = floatArrayOf(0.25f, 0.5f, 0.8f, 0.45f, 1f, 0.6f, 0.35f, 0.7f, 0.3f)
        for (i in 0 until bars) {
            val bh = screenH * 0.55f * heights[i]
            drawRoundRect(
                ink.copy(alpha = if (lit) 0.85f else 0.3f),
                topLeft = Offset(pad * 2 + i * bw * 2, midY - bh / 2),
                size = Size(bw, bh),
                cornerRadius = CornerRadius(bw / 2, bw / 2),
            )
        }
        // Record button.
        val btnR = w * 0.12f
        val btnC = Offset(w / 2, pad + screenH + (h - pad - screenH) / 2f)
        drawCircle(c.danger.copy(alpha = if (lit) 0.9f else 0.4f), radius = btnR, center = btnC)
        drawCircle(Color.White.copy(alpha = 0.35f), radius = btnR, center = btnC, style = Stroke(1.dp.toPx()))
    }
}

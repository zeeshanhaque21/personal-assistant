package app.notebuddy.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.DeviceState
import app.notebuddy.domain.DeviceMode
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.WifiState
import app.notebuddy.ui.Format
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.ActionRow
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.NoteBuddyProgressBar
import app.notebuddy.ui.components.Divider
import app.notebuddy.ui.components.GlassTextField
import app.notebuddy.ui.components.GlassTopBar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.LocalSheets
import app.notebuddy.ui.components.MessageState
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.ScreenTitle
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetTitle
import app.notebuddy.ui.components.StatusDot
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

@Composable
fun DeviceScreen() {
    val services = LocalServices.current
    val nav = LocalNavigator.current
    val sheets = LocalSheets.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val device by services.device.state.collectAsStateWithLifecycle()
    val haze = LocalHazeState.current
    val density = LocalDensity.current
    var topPx by remember { mutableIntStateOf(0) }
    var syncing by remember { mutableStateOf(false) }
    var modeBusy by remember { mutableStateOf(false) }
    val reachable = device.link == LinkState.BLE_CONNECTED || device.link == LinkState.TRANSFERRING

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
            if (device.link == LinkState.UNPAIRED) {
                GlassCard(Modifier.fillMaxWidth()) {
                    MessageState(
                        icon = Icons.Rounded.Bluetooth,
                        title = "No Note Buddy paired",
                        body = "Pair over Bluetooth once. After that, notes move to this phone on their own.",
                    ) {
                        var adopting by remember { mutableStateOf(false) }
                        PrimaryButton(
                            if (adopting) "Looking…" else "Pair a device",
                            enabled = !adopting,
                            onClick = { nav.push(Route.Pair) },
                        )
                        // Android keeps its bond outside app data, so a reinstall
                        // leaves the device paired to this phone while the app has
                        // no record of it. Offer that before making the user unpair
                        // by hand in system settings.
                        QuietButton(
                            if (adopting) "Checking this phone…" else "This phone is already paired?",
                            enabled = !adopting,
                            onClick = {
                                adopting = true
                                scope.launch {
                                    val r = services.device.adoptBondedDevice()
                                    adopting = false
                                    messenger.show(
                                        if (r.getOrNull() == null) {
                                            "No paired Note Buddy found on this phone"
                                        } else {
                                            "Note Buddy restored"
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            } else {
                HeroCard(device)
                GlassCard(Modifier.fillMaxWidth()) {
                    Text(if (reachable) "Recording mode" else "Last confirmed mode", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (device.mode) {
                            DeviceMode.ALWAYS_ON -> "Always on: continuously listening, saving speech to SD."
                            DeviceMode.STANDBY -> "Standby: sleeps between button activity and bounded sync attempts."
                            null -> "Wake the device to read its mode. Older firmware needs an update."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text("Changes appear only after the device confirms. Wake a sleeping device first.", style = MaterialTheme.typography.bodySmall)
                    if (reachable && device.mode == DeviceMode.ALWAYS_ON && !device.captureActive) {
                        Text("Capture stopped. Saved notes remain. Select standby and retry always on.", color = NoteBuddyTheme.colors.danger)
                    }
                    if (device.captureDroppedChunks > 0) {
                        Text("Last capture reported ${device.captureDroppedChunks} dropped audio chunks; recordings may have gaps.", color = NoteBuddyTheme.colors.danger)
                    }
                    for (mode in DeviceMode.entries) {
                        SecondaryButton(
                            text = if (mode == DeviceMode.ALWAYS_ON) "Always on" else "Standby",
                            enabled = !modeBusy && !syncing && device.link != LinkState.TRANSFERRING && (device.mode != mode || !reachable),
                            onClick = {
                                modeBusy = true
                                scope.launch {
                                    try {
                                        services.device.setMode(mode).fold(
                                            onSuccess = { messenger.show("Device confirmed ${if (mode == DeviceMode.ALWAYS_ON) "always on" else "standby"}") },
                                            onFailure = { messenger.show("Mode unchanged: ${it.message}") },
                                        )
                                    } finally { modeBusy = false }
                                }
                            },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    StatTile(
                        icon = batteryIcon(device.batteryPct, device.charging),
                        label = "Battery",
                        value = device.batteryPct?.let { "$it%" } ?: "Unknown",
                        detail = when (device.charging) {
                            // chg means external power; a full pack on USB is not charging.
                            true -> if ((device.batteryPct ?: 0) >= 100) "Plugged in" else "Charging"
                            false -> "On battery"
                            null -> null
                        },
                        progress = device.batteryPct?.let { it / 100f },
                        valueColor = batteryColor(device.batteryPct, NoteBuddyTheme.colors),
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    val used = device.sdUsedMb
                    val total = device.sdTotalMb
                    StatTile(
                        icon = Icons.Rounded.SdStorage,
                        label = "Storage",
                        value = if (used != null && total != null && total > 0) "${(used * 100 / total)}%" else "Unknown",
                        detail = if (used != null && total != null) "${Format.megabytes(used)} of ${Format.megabytes(total)}" else null,
                        progress = if (used != null && total != null && total > 0) used.toFloat() / total else null,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                GlassCard(Modifier.fillMaxWidth()) {
                    InfoRow(if (device.wifi == WifiState.UP) Icons.Rounded.Wifi else Icons.Rounded.WifiOff, "Wi-Fi", buildString {
                        append(device.wifi.label(device.wifiSsid))
                        device.wifiSsid?.let { append(" · $it") }
                    }, device.ip)
                    Divider(Modifier.padding(vertical = Space.xs))
                    InfoRow(Icons.Rounded.SystemUpdateAlt, "Firmware", device.firmware ?: "Unknown", null)
                    Divider(Modifier.padding(vertical = Space.xs))
                    val offline = !reachable
                    // While connected the timestamp only moves on Status changes, so "Now" alone is the honest value.
                    InfoRow(Icons.Rounded.Schedule, "Last seen", if (offline) Format.ago(device.lastSeen) else "Now", device.lastSeen?.takeIf { offline }?.let { Format.fullDate(it) })
                    Divider(Modifier.padding(vertical = Space.xs))
                    // Which network the device is actually on: "home" means the LAN
                    // address works, "fallback" means it joined this phone's hotspot
                    // because home was out of reach.
                    InfoRow(
                        Icons.Rounded.Wifi,
                        "Reachable on",
                        when (device.network) {
                            "device_ap" -> "Device hotspot"
                            "fallback" -> "This phone's hotspot"
                            "home" -> "Home Wi-Fi"
                            else -> "Not connected"
                        },
                        null,
                    )
                    Divider(Modifier.padding(vertical = Space.xs))
                    var hotspotBusy by remember { mutableStateOf(false) }
                    InfoRow(
                        Icons.Rounded.Link,
                        if (device.deviceHotspotCapable) "Legacy phone hotspot" else "Off-LAN transfer",
                        if (device.network == "fallback") "On" else "Off",
                        if (device.deviceHotspotCapable) "Sync uses the device's private hotspot; Android may ask you to approve the connection. This is an optional legacy fallback."
                        else "Lets the device use this phone's hotspot when home Wi-Fi is out of reach",
                    )
                    QuietButton(
                        text = when {
                            hotspotBusy -> "Working…"
                            device.network == "fallback" -> "Turn off"
                            else -> "Turn on"
                        },
                        enabled = !hotspotBusy,
                        onClick = {
                            val turningOff = device.network == "fallback"
                            hotspotBusy = true
                            scope.launch {
                                val r = if (turningOff) {
                                    services.device.clearHotspotFallback()
                                } else {
                                    services.device.provisionHotspotFallback()
                                }
                                hotspotBusy = false
                                r.fold(
                                    onSuccess = {
                                        messenger.show(if (turningOff) "Off-LAN transfer off" else "Device can now use this phone's hotspot")
                                    },
                                    onFailure = {
                                        messenger.show("Could not set that up: ${it.message ?: "unknown"}")
                                    },
                                )
                            }
                        },
                    )
                }
                GlassCard(Modifier.fillMaxWidth()) {
                    PrimaryButton(
                        if (device.pendingNotes > 0) "Sync ${device.pendingNotes} note${if (device.pendingNotes == 1) "" else "s"} now" else "Sync now",
                        loading = syncing,
                        enabled = !modeBusy,
                        icon = Icons.Rounded.Sync,
                        onClick = {
                            scope.launch {
                                syncing = true
                                services.device.syncNow().fold(
                                    onSuccess = { messenger.show(if (it == 0) "Nothing new on the device" else "Transferring $it note${if (it == 1) "" else "s"}") },
                                    onFailure = { messenger.show(it.message ?: "Could not reach the device") },
                                )
                                syncing = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(Space.s))
                    ActionRow(Icons.Rounded.Wifi, "Change Wi-Fi", onClick = { sheets.show { WifiSheet(sheets, device.wifiSsid) } }, subtitle = "The network your Note Buddy uses to send recordings")
                    ActionRow(Icons.Rounded.LinkOff, "Forget device", onClick = { sheets.show { ForgetSheet(sheets, device) } }, color = NoteBuddyTheme.colors.danger, subtitle = "Unpair. Notes already on this phone stay.")
                }
            }
        }
        GlassTopBar(
            modifier = Modifier.onSizeChanged { topPx = it.height },
            title = { ScreenTitle("Device") },
        )
    }
}

@Composable
private fun HeroCard(device: DeviceState) {
    val c = NoteBuddyTheme.colors
    GlassCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            DeviceGlyph(Modifier.size(width = 64.dp, height = 88.dp), lit = device.link != LinkState.OFFLINE)
            Spacer(Modifier.width(Space.l))
            Column(Modifier.weight(1f)) {
                Text(device.name ?: "Note Buddy", style = MaterialTheme.typography.titleLarge, color = c.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(Space.xxs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(device.link.color(c), pulsing = device.link == LinkState.TRANSFERRING || device.link == LinkState.SEARCHING, size = 8)
                    Spacer(Modifier.width(Space.xs))
                    Text(device.linkLabel(), style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
                }
                device.mac?.let {
                    Spacer(Modifier.height(Space.xxs))
                    Text(it, style = MaterialTheme.typography.bodySmall.merge(NumericStyle), color = c.textSecondary)
                }
                if (device.recording || device.pendingNotes > 0) {
                    Spacer(Modifier.height(Space.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
                        if (device.recording && (device.link == LinkState.BLE_CONNECTED || device.link == LinkState.TRANSFERRING)) RecordingPill()
                        if (device.pendingNotes > 0) {
                            Text("${device.pendingNotes} waiting to transfer", style = MaterialTheme.typography.labelMedium, color = c.textPrimary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(
    icon: ImageVector,
    label: String,
    value: String,
    detail: String?,
    progress: Float?,
    modifier: Modifier = Modifier,
    valueColor: androidx.compose.ui.graphics.Color = NoteBuddyTheme.colors.textPrimary,
) {
    val c = NoteBuddyTheme.colors
    GlassCard(modifier, contentPadding = PaddingValues(Space.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = c.textSecondary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(Space.xs))
            Text(label, style = MaterialTheme.typography.labelLarge, color = c.textSecondary)
        }
        Spacer(Modifier.height(Space.xs))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) {}) {
            Text(value, style = MaterialTheme.typography.headlineMedium.merge(NumericStyle), color = valueColor)
            if (detail == "Charging") {
                Spacer(Modifier.width(Space.xxs))
                Icon(Icons.Rounded.Bolt, null, tint = c.warning, modifier = Modifier.size(22.dp))
            }
        }
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
        Spacer(Modifier.weight(1f))
        if (progress != null) {
            Spacer(Modifier.height(Space.s))
            NoteBuddyProgressBar(progress, color = if (valueColor == c.textPrimary) c.accent else valueColor)
        }
    }
}

@Composable
private fun ColumnScope.InfoRow(icon: ImageVector, label: String, value: String, detail: String?) {
    val c = NoteBuddyTheme.colors
    Row(Modifier.fillMaxWidth().padding(vertical = Space.xxs).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = c.textSecondary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = c.textSecondary)
            Text(value, style = MaterialTheme.typography.titleSmall, color = c.textPrimary)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall.merge(NumericStyle), color = c.textSecondary)
        }
    }
}

@Composable
fun WifiForm(initialSsid: String?, submitLabel: String, onSubmitted: () -> Unit, secondary: (@Composable () -> Unit)? = null) {
    val services = LocalServices.current
    val scope = rememberCoroutineScope()
    var ssid by remember { mutableStateOf(initialSsid.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() {
        if (ssid.isBlank()) {
            error = "Enter the network name"
            return
        }
        scope.launch {
            busy = true
            error = null
            services.device.provisionWifi(ssid.trim(), password).fold(
                onSuccess = { onSubmitted() },
                onFailure = { error = it.message ?: "The device could not join this network" },
            )
            busy = false
        }
    }
    GlassTextField(ssid, { ssid = it; error = null }, label = "Network name (SSID)", placeholder = "Home Wi-Fi", leading = Icons.Rounded.Wifi)
    Spacer(Modifier.height(Space.m))
    GlassTextField(
        password,
        { password = it; error = null },
        label = "Password",
        password = true,
        imeAction = ImeAction.Done,
        keyboardType = KeyboardType.Password,
        onIme = ::submit,
        supporting = error ?: "Sent to the device over the encrypted Bluetooth link. Only the device keeps it.",
        isError = error != null,
    )
    Spacer(Modifier.height(Space.xl))
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        if (secondary != null) Box(Modifier.weight(1f)) { secondary() }
        PrimaryButton(submitLabel, onClick = ::submit, loading = busy, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun WifiSheet(sheets: SheetController, currentSsid: String?) {
    val messenger = LocalMessenger.current
    SheetTitle("Change Wi-Fi", "Your Note Buddy joins this 2.4 GHz network to send recordings to the phone.")
    WifiForm(
        initialSsid = currentSsid,
        submitLabel = "Save",
        onSubmitted = {
            sheets.hide()
            messenger.show("Wi-Fi updated on your Note Buddy")
        },
        secondary = { SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.fillMaxWidth()) },
    )
}

@Composable
private fun ForgetSheet(sheets: SheetController, device: DeviceState) {
    val services = LocalServices.current
    val messenger = LocalMessenger.current
    val scope = rememberCoroutineScope()
    val c = NoteBuddyTheme.colors
    var busy by remember { mutableStateOf(false) }
    SheetTitle(
        "Forget ${device.name ?: "this device"}?",
        "The phone stops syncing with it. Notes already here stay. Recordings still on the device stay there until you pair again.",
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        SecondaryButton("Cancel", onClick = { sheets.hide() }, modifier = Modifier.weight(1f))
        SecondaryButton(
            "Forget",
            loading = busy,
            contentColor = c.danger,
            onClick = {
                scope.launch {
                    busy = true
                    services.device.forget().fold(
                        onSuccess = {
                            sheets.hide()
                            messenger.show("Device forgotten")
                        },
                        onFailure = { messenger.show(it.message ?: "Could not forget the device") },
                    )
                    busy = false
                }
            },
            modifier = Modifier.weight(1f),
        )
    }
}

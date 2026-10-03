package app.notebuddy.ui.onboarding

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.notebuddy.domain.LinkState
import app.notebuddy.domain.ModelState
import app.notebuddy.domain.PairingStep
import app.notebuddy.domain.WifiState
import app.notebuddy.ui.Format
import app.notebuddy.ui.LocalServices
import app.notebuddy.ui.components.GlassIconButton
import app.notebuddy.ui.components.PrimaryButton
import app.notebuddy.ui.components.QuietButton
import app.notebuddy.ui.components.SecondaryButton
import app.notebuddy.ui.device.DeviceGlyph
import app.notebuddy.ui.device.WifiForm
import app.notebuddy.ui.glass.GlassCard
import app.notebuddy.ui.settings.ModelRows
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import kotlinx.coroutines.launch

private const val STEPS = 6 // welcome, permissions, pair, wifi, models, done

/** Android 17 runtime permission for reaching the device's HTTP server on the LAN. */
internal const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

@Composable
fun OnboardingFlow(startStep: Int, onFinish: () -> Unit) {
    var step by rememberSaveable(startStep) { mutableIntStateOf(startStep.coerceIn(0, STEPS - 1)) }
    var forward by rememberSaveable { mutableIntStateOf(1) }
    val reduce = NoteBuddyTheme.reduceMotion
    fun go(to: Int) {
        forward = if (to > step) 1 else -1
        step = to.coerceIn(0, STEPS - 1)
    }
    BackHandler(step > 0) { go(step - 1) }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(48.dp)) {
                if (step in 1 until STEPS - 1) GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onClick = { go(step - 1) })
            }
            StepDots(step, Modifier.weight(1f))
            Spacer(Modifier.size(48.dp))
        }
        AnimatedContent(
            targetState = step,
            transitionSpec = {
                if (reduce) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    (slideInHorizontally(spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow)) { it / 4 * forward } + fadeIn(tween(250))) togetherWith
                        (slideOutHorizontally(tween(220)) { -it / 6 * forward } + fadeOut(tween(160)))
                }
            },
            modifier = Modifier.weight(1f),
            label = "onboarding-step",
        ) { s ->
            when (s) {
                0 -> WelcomeStep(onNext = { go(1) })
                1 -> PermissionsStep(onNext = { go(2) })
                2 -> PairStep(onNext = { go(3) }, onSkip = { go(4) })
                3 -> WifiStep(onNext = { go(4) })
                4 -> ModelsStep(onNext = { go(5) })
                else -> DoneStep(onFinish)
            }
        }
    }
}

@Composable
private fun StepDots(step: Int, modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    Row(
        modifier.semantics { contentDescription = "Step ${step + 1} of $STEPS" },
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(STEPS) { i ->
            val w by animateDpAsState(if (i == step) 22.dp else 7.dp, spring(stiffness = Spring.StiffnessMediumLow), label = "dot-w")
            val color by animateColorAsState(if (i <= step) c.accent else c.textSecondary.copy(alpha = 0.35f), label = "dot-c")
            Box(Modifier.size(width = w, height = 7.dp).clip(CircleShape).background(color))
        }
    }
}

/** Scrollable step body with a pinned action area at the bottom. */
@Composable
private fun StepScaffold(
    title: String,
    body: String?,
    actions: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = NoteBuddyTheme.colors
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.gutter),
        ) {
            Spacer(Modifier.height(Space.s))
            Text(title, style = MaterialTheme.typography.headlineMedium, color = c.textPrimary, modifier = Modifier.semantics { heading() })
            if (body != null) {
                Spacer(Modifier.height(Space.xs))
                Text(body, style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
            }
            Spacer(Modifier.height(Space.xl))
            content()
            Spacer(Modifier.height(Space.l))
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.xxs),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = actions,
        )
    }
}

@Composable
private fun WelcomeStep(onNext: () -> Unit) {
    val c = NoteBuddyTheme.colors
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = Space.gutter),
        ) {
            Spacer(Modifier.height(Space.xl))
            DeviceGlyph(Modifier.size(width = 84.dp, height = 116.dp))
            Spacer(Modifier.height(Space.xxl))
            Text("Note Buddy", style = MaterialTheme.typography.labelLarge, color = c.accent)
            Spacer(Modifier.height(Space.xs))
            Text(
                "Your voice notes, transcribed on your phone.",
                style = MaterialTheme.typography.displaySmall,
                color = c.textPrimary,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(Space.xl))
            Feature(Icons.Rounded.Lock, "Private by design", "Recording, transcription and speaker labels all happen on devices you own.")
            Feature(Icons.Rounded.RecordVoiceOver, "Knows who said what", "Every line is labeled by speaker, with word-level timing you can tap to replay.")
            Feature(Icons.Rounded.PhoneAndroid, "Stays on this phone", "Notes are stored only in the app on this phone. Share any note as Markdown when you want to.")
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.m)) {
            PrimaryButton("Get started", onClick = onNext, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Feature(icon: ImageVector, title: String, body: String) {
    val c = NoteBuddyTheme.colors
    Row(Modifier.padding(vertical = Space.s), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(c.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = c.accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(Space.m))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = c.textPrimary)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
        }
    }
}

@Composable
private fun PermissionsStep(onNext: () -> Unit) {
    val services = LocalServices.current
    val missing by services.device.missingPermissions.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        services.device.onPermissionsChanged()
        onNext()
    }
    val btMissing = missing.any { it == Manifest.permission.BLUETOOTH_SCAN || it == Manifest.permission.BLUETOOTH_CONNECT }
    val asksNotifications = Build.VERSION.SDK_INT >= 33
    val notifMissing = asksNotifications && Manifest.permission.POST_NOTIFICATIONS in missing
    val wifiMissing = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES in missing
        else Manifest.permission.ACCESS_FINE_LOCATION in missing
    // Only Android 17+ has (and asks for) local network access.
    val asksLocalNetwork = Build.VERSION.SDK_INT >= 37
    val lanMissing = LOCAL_NETWORK in missing
    StepScaffold(
        title = "Connect your device",
        body = "Android asks next. Here is what each one is for.",
        actions = {
            if (missing.isEmpty()) {
                PrimaryButton("Continue", onClick = onNext, modifier = Modifier.fillMaxWidth())
            } else {
                PrimaryButton("Allow", onClick = { launcher.launch(missing.toTypedArray()) }, modifier = Modifier.fillMaxWidth())
                QuietButton("Not now", onClick = onNext, color = NoteBuddyTheme.colors.textSecondary)
            }
        },
    ) {
        GlassCard(Modifier.fillMaxWidth()) {
            PermissionRow(Icons.Rounded.Bluetooth, "Nearby devices", "Finds your Note Buddy and keeps a quiet Bluetooth link to it. Required for pairing.", granted = !btMissing)
            Spacer(Modifier.height(Space.l))
            PermissionRow(Icons.Rounded.Wifi, "Device Wi-Fi", if (Build.VERSION.SDK_INT >= 33)
                "Receives recordings through the device's private hotspot. Android may ask you to approve the connection."
                else "Android 12 requires precise location permission to join the device hotspot. Note Buddy does not read your location.", granted = !wifiMissing)
            Spacer(Modifier.height(Space.l))
            if (asksLocalNetwork) {
                PermissionRow(Icons.Rounded.Wifi, "Devices on your network", "Allows recording downloads over local Wi-Fi, including the device hotspot.", granted = !lanMissing)
                Spacer(Modifier.height(Space.l))
            }
            if (asksNotifications) PermissionRow(Icons.Rounded.Notifications, "Notifications", "Shows progress and alerts you when a Wi-Fi connection needs approval. Optional.", granted = !notifMissing)
        }
        Spacer(Modifier.height(Space.m))
        Text(
            "Note Buddy never uses your location, contacts or microphone.",
            style = MaterialTheme.typography.bodyMedium,
            color = NoteBuddyTheme.colors.textSecondary,
            modifier = Modifier.padding(horizontal = Space.xxs),
        )
    }
}

@Composable
private fun PairStep(onNext: () -> Unit, onSkip: () -> Unit) {
    val services = LocalServices.current
    val device by services.device.state.collectAsStateWithLifecycle()
    val pairing by services.device.pairing.collectAsStateWithLifecycle()
    // Already paired before this flow started (not just now): say so instead of scanning.
    // SEARCHING comes from this step's own scan, so it does not count as paired.
    val alreadyPaired = device.link != LinkState.UNPAIRED && device.link != LinkState.SEARCHING && pairing.step != PairingStep.DONE
    StepScaffold(
        title = "Pair your Note Buddy",
        body = "Keep it within arm's reach. It shows a code; Android asks you to type it.",
        actions = {
            if (alreadyPaired) {
                PrimaryButton("Continue", onClick = onNext, modifier = Modifier.fillMaxWidth())
            } else if (pairing.step != PairingStep.DONE) {
                QuietButton("Pair later", onClick = onSkip, color = NoteBuddyTheme.colors.textSecondary)
            }
        },
    ) {
        if (alreadyPaired) {
            GlassCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceGlyph(Modifier.size(width = 40.dp, height = 55.dp))
                    Spacer(Modifier.width(Space.m))
                    Column(Modifier.weight(1f)) {
                        Text("Already paired", style = MaterialTheme.typography.labelLarge, color = NoteBuddyTheme.colors.success)
                        Text(device.name ?: "Note Buddy", style = MaterialTheme.typography.titleMedium, color = NoteBuddyTheme.colors.textPrimary)
                    }
                }
            }
        } else {
            PairContent(onPaired = onNext)
        }
    }
}

@Composable
private fun WifiStep(onNext: () -> Unit) {
    val services = LocalServices.current
    val device by services.device.state.collectAsStateWithLifecycle()
    StepScaffold(
        title = "Connect it to Wi-Fi",
        body = "Recordings travel over Wi-Fi, which is about 50 times faster than Bluetooth. Use a 2.4 GHz network the phone also uses.",
        actions = {},
    ) {
        if (device.wifi == WifiState.UP) {
            GlassCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Wifi, null, tint = NoteBuddyTheme.colors.success, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(Space.s))
                    Text("Connected to ${device.wifiSsid ?: "Wi-Fi"}", style = MaterialTheme.typography.titleMedium, color = NoteBuddyTheme.colors.textPrimary)
                }
                Spacer(Modifier.height(Space.l))
                PrimaryButton("Continue", onClick = onNext, modifier = Modifier.fillMaxWidth())
            }
        } else {
            GlassCard(Modifier.fillMaxWidth()) {
                WifiForm(
                    initialSsid = device.wifiSsid,
                    submitLabel = "Connect",
                    onSubmitted = onNext,
                    secondary = { SecondaryButton("Skip", onClick = onNext, modifier = Modifier.fillMaxWidth()) },
                )
            }
        }
    }
}

@Composable
private fun ModelsStep(onNext: () -> Unit) {
    val services = LocalServices.current
    val scope = rememberCoroutineScope()
    val models by services.models.models.collectAsStateWithLifecycle()
    val ready by services.models.allReady.collectAsStateWithLifecycle()
    val total = models.sumOf { it.sizeBytes }
    val downloading = models.any { it.state == ModelState.DOWNLOADING || it.state == ModelState.VERIFYING }
    val failed = models.firstOrNull { it.state == ModelState.FAILED }
    StepScaffold(
        title = "Download the speech models",
        body = "About ${Format.bytes(total)}, once. They let this phone transcribe and label speakers with no internet. Wi-Fi recommended.",
        actions = {
            when {
                ready -> PrimaryButton("Continue", onClick = onNext, modifier = Modifier.fillMaxWidth())
                downloading -> SecondaryButton("Continue in background", onClick = onNext, modifier = Modifier.fillMaxWidth())
                else -> {
                    PrimaryButton(if (failed != null) "Try again" else "Download ${Format.bytes(total)}", onClick = { scope.launch { services.models.downloadAll() } }, modifier = Modifier.fillMaxWidth())
                    QuietButton("Later", onClick = onNext, color = NoteBuddyTheme.colors.textSecondary)
                }
            }
        },
    ) {
        GlassCard(Modifier.fillMaxWidth()) { ModelRows(models) }
        if (downloading) {
            Spacer(Modifier.height(Space.m))
            Text(
                "You can keep going. Downloads continue in the background, and notes wait in the queue until the models are ready.",
                style = MaterialTheme.typography.bodyMedium,
                color = NoteBuddyTheme.colors.textSecondary,
                modifier = Modifier.padding(horizontal = Space.xxs),
            )
        }
    }
}

@Composable
private fun DoneStep(onFinish: () -> Unit) {
    val c = NoteBuddyTheme.colors
    StepScaffold(
        title = "All set",
        body = "Press record on your Note Buddy. Notes show up here, transcribed with who said what.",
        actions = { PrimaryButton("Open Note Buddy", onClick = onFinish, modifier = Modifier.fillMaxWidth()) },
    ) {
        GlassCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DeviceGlyph(Modifier.size(width = 48.dp, height = 66.dp))
                Spacer(Modifier.width(Space.l))
                Column(Modifier.weight(1f)) {
                    Text("Tip", style = MaterialTheme.typography.labelLarge, color = c.accent)
                    Text("Tap any word in a transcript to jump the audio there.", style = MaterialTheme.typography.bodyLarge, color = c.textPrimary)
                }
            }
        }
    }
}

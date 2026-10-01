package app.notebuddy.ui.device

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.notebuddy.domain.LinkState
import app.notebuddy.ui.LocalServices
import kotlinx.coroutines.launch

/** Foreground sync requests newly added permissions even for an already paired device. */
@Composable
internal fun rememberDeviceSync(
    onResult: (Result<Int>) -> Unit,
    onBusyChanged: (Boolean) -> Unit = {},
): () -> Unit {
    val services = LocalServices.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resultCallback by rememberUpdatedState(onResult)
    val busyCallback by rememberUpdatedState(onBusyChanged)
    var busy by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }

    fun missingPermissions(): List<String> {
        services.device.onPermissionsChanged()
        // Notifications are optional and must never gate a user-started sync.
        return services.device.missingPermissions.value.filterNot { it == Manifest.permission.POST_NOTIFICATIONS }
    }

    fun finish(result: Result<Int>) {
        busy = false
        busyCallback(false)
        resultCallback(result)
    }

    fun sync() {
        scope.launch {
            try {
                resultCallback(services.device.syncNow())
            } finally {
                busy = false
                busyCallback(false)
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (missingPermissions().isEmpty()) {
            sync()
        } else {
            showSettings = true
            finish(Result.failure(SecurityException("Allow device Wi-Fi access in app settings to sync")))
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Allow device connections") },
            text = { Text("Sync needs Bluetooth and device Wi-Fi access. Android may show them together as Nearby devices. Allow the missing access in app settings, then tap Sync again.") },
            confirmButton = {
                TextButton(onClick = {
                    showSettings = false
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }) { Text("Open app settings") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Not now") } },
        )
    }

    return {
        if (!busy) {
            if (services.device.state.value.link == LinkState.UNPAIRED) {
                finish(Result.failure(IllegalStateException("No Note Buddy paired")))
            } else {
                busy = true
                busyCallback(true)
                val missing = missingPermissions()
                if (missing.isEmpty()) sync()
                else launcher.launch(missing.toTypedArray())
            }
        }
    }
}

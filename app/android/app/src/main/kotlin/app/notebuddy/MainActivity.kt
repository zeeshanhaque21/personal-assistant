package app.notebuddy

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.notebuddy.ui.NoteBuddyRoot
import app.notebuddy.ui.nav.Route

class MainActivity : ComponentActivity() {
    private var deepLink by mutableStateOf<DebugLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Fully transparent bars; the glass surfaces handle legibility, including under 3-button nav.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        window.isNavigationBarContrastEnforced = false
        // Parsed even on recreation: a config change right after launch must not drop the debug link.
        deepLink = DebugLink.from(intent)
        setContent { NoteBuddyRoot(app = application as NoteBuddyApp, debugLink = deepLink) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        deepLink = DebugLink.from(intent)
    }
}

/**
 * Debug-only navigation for screenshots and QA, for example:
 * `adb shell am start -n app.notebuddy.demo/app.notebuddy.MainActivity --es route note:demo-06`
 * Extras: route (home, device, settings, about, pair, note:<uid>), onboarding (int step 0-5),
 * stage (demo only: empty, full, unpaired, paired, models-missing).
 */
data class DebugLink(val route: Route?, val onboardingStep: Int?, val stage: String?, val nonce: Long = System.nanoTime()) {
    companion object {
        fun from(intent: Intent?): DebugLink? {
            if (!BuildConfig.DEBUG || intent == null) return null
            val route = intent.getStringExtra("route")?.let(Route::parse)
            val step = if (intent.hasExtra("onboarding")) intent.getIntExtra("onboarding", 0) else null
            val stage = intent.getStringExtra("stage")
            if (route == null && step == null && stage == null) return null
            return DebugLink(route, step, stage)
        }
    }
}

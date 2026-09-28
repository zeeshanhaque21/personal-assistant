package app.notebuddy.ui.theme

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

object Space {
    val xxs = 4.dp
    val xs = 8.dp
    val s = 12.dp
    val m = 16.dp
    val l = 20.dp
    val xl = 24.dp
    val xxl = 32.dp
    val xxxl = 40.dp
    /** Horizontal screen gutter. */
    val gutter = 20.dp
}

object Radius {
    val s = 14.dp
    val m = 20.dp
    val l = 26.dp
    val xl = 32.dp
}

val LocalNoteBuddyColors = staticCompositionLocalOf { DarkNoteBuddyColors }

/** True when the user turned animations off (animator duration scale 0). */
val LocalReduceMotion = staticCompositionLocalOf { false }

object NoteBuddyTheme {
    val colors: NoteBuddyColors
        @Composable @ReadOnlyComposable get() = LocalNoteBuddyColors.current
    val reduceMotion: Boolean
        @Composable @ReadOnlyComposable get() = LocalReduceMotion.current
}

@Composable
fun NoteBuddyTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val colors = if (darkTheme) DarkNoteBuddyColors else LightNoteBuddyColors
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val scheme = if (darkTheme) {
        darkColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = colors.accentSoft,
            onPrimaryContainer = colors.textPrimary,
            secondary = colors.accent,
            onSecondary = colors.onAccent,
            background = colors.backdropBase,
            onBackground = colors.textPrimary,
            surface = Color(0xFF141724),
            onSurface = colors.textPrimary,
            surfaceVariant = Color(0xFF1D2130),
            onSurfaceVariant = colors.textSecondary,
            surfaceContainerHigh = Color(0xFF1B1F2D),
            surfaceContainerHighest = Color(0xFF22273A),
            outline = Color(0xFF5C6275),
            outlineVariant = Color(0xFF2E3344),
            error = colors.danger,
            onError = Color(0xFF3A0B0B),
        )
    } else {
        lightColorScheme(
            primary = colors.accent,
            onPrimary = colors.onAccent,
            primaryContainer = Color(0xFFE3E2FF),
            onPrimaryContainer = colors.textPrimary,
            secondary = colors.accent,
            onSecondary = colors.onAccent,
            background = colors.backdropBase,
            onBackground = colors.textPrimary,
            surface = Color(0xFFF9FAFD),
            onSurface = colors.textPrimary,
            surfaceVariant = Color(0xFFE6E8F1),
            onSurfaceVariant = colors.textSecondary,
            surfaceContainerHigh = Color(0xFFF1F2F8),
            surfaceContainerHighest = Color(0xFFE9EBF3),
            outline = Color(0xFF8A8FA3),
            outlineVariant = Color(0xFFD3D6E2),
            error = colors.danger,
            onError = Color.White,
        )
    }
    CompositionLocalProvider(
        LocalNoteBuddyColors provides colors,
        LocalReduceMotion provides reduceMotion,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = NoteBuddyTypography,
            shapes = Shapes(
                extraSmall = RoundedCornerShape(10.dp),
                small = RoundedCornerShape(Radius.s),
                medium = RoundedCornerShape(Radius.m),
                large = RoundedCornerShape(Radius.l),
                extraLarge = RoundedCornerShape(Radius.xl),
            ),
            content = content,
        )
    }
}

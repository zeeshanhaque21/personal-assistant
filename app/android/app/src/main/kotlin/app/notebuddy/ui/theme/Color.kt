package app.notebuddy.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Note Buddy color tokens. Every text/background pair used on glass is listed with its measured
 * contrast in docs/DESIGN.md; change a value here and re-run the contrast check.
 */
@Immutable
data class NoteBuddyColors(
    val isDark: Boolean,
    /** Solid window color under the aurora. */
    val backdropBase: Color,
    /** Aurora blobs, drawn as radial gradients over [backdropBase]. */
    val aurora: List<Color>,
    /** Frosted card fill (no blur, the aurora behind is already soft). */
    val glassFill: Color,
    /** Tint over blurred bars, sheets and the player. */
    val glassBarTint: Color,
    val glassEdgeTop: Color,
    val glassEdgeBottom: Color,
    val shadow: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val info: Color,
    val neutralChip: Color,
    val speakers: List<Color>,
    val scrim: Color,
    val divider: Color,
    val fieldFill: Color,
)

val DarkNoteBuddyColors = NoteBuddyColors(
    isDark = true,
    backdropBase = Color(0xFF090B11),
    aurora = listOf(Color(0xFF4F4FC9), Color(0xFF12877F), Color(0xFF9C4068)),
    glassFill = Color(0xFF161926).copy(alpha = 0.66f),
    glassBarTint = Color(0xFF10131D).copy(alpha = 0.72f),
    glassEdgeTop = Color.White.copy(alpha = 0.16f),
    glassEdgeBottom = Color.White.copy(alpha = 0.04f),
    shadow = Color.Black.copy(alpha = 0.45f),
    textPrimary = Color(0xFFF2F3F8),
    textSecondary = Color(0xFFB3B8C8),
    accent = Color(0xFFAEB5FF),
    onAccent = Color(0xFF12143A),
    accentSoft = Color(0xFFAEB5FF).copy(alpha = 0.16f),
    success = Color(0xFF7FE0B6),
    warning = Color(0xFFF4C57A),
    danger = Color(0xFFFF9E9E),
    info = Color(0xFF8FCBFF),
    neutralChip = Color(0xFFC9CDDA),
    speakers = listOf(
        Color(0xFFAEB5FF), // iris
        Color(0xFF6FE0CC), // teal
        Color(0xFFF4C57A), // amber
        Color(0xFFFF9FBB), // rose
        Color(0xFF8FCBFF), // sky
        Color(0xFFBBE36E), // lime
        Color(0xFFFFAB8C), // coral
        Color(0xFFE2A8FF), // orchid
    ),
    scrim = Color.Black.copy(alpha = 0.55f),
    divider = Color.White.copy(alpha = 0.08f),
    fieldFill = Color.White.copy(alpha = 0.06f),
)

val LightNoteBuddyColors = NoteBuddyColors(
    isDark = false,
    backdropBase = Color(0xFFEDEFF6),
    aurora = listOf(Color(0xFFB9BBFF), Color(0xFF9EE2D4), Color(0xFFFFC7B3)),
    glassFill = Color.White.copy(alpha = 0.62f),
    glassBarTint = Color(0xFFF7F8FC).copy(alpha = 0.80f),
    glassEdgeTop = Color.White.copy(alpha = 0.95f),
    glassEdgeBottom = Color.White.copy(alpha = 0.35f),
    shadow = Color(0xFF2A2F55).copy(alpha = 0.10f),
    textPrimary = Color(0xFF11131B),
    textSecondary = Color(0xFF4A4F61),
    accent = Color(0xFF4640C2),
    onAccent = Color.White,
    accentSoft = Color(0xFF4640C2).copy(alpha = 0.10f),
    success = Color(0xFF0A6A49),
    warning = Color(0xFF855400),
    danger = Color(0xFFB0261C),
    info = Color(0xFF0A5FA8),
    neutralChip = Color(0xFF454A5C),
    speakers = listOf(
        Color(0xFF4640C2), // iris
        Color(0xFF0A7064), // teal
        Color(0xFF855400), // amber
        Color(0xFFAC2D5A), // rose
        Color(0xFF0A5FA8), // sky
        Color(0xFF4A700A), // lime
        Color(0xFFA3401B), // coral
        Color(0xFF8531B3), // orchid
    ),
    scrim = Color(0xFF1A1D2B).copy(alpha = 0.32f),
    divider = Color(0xFF11131B).copy(alpha = 0.08f),
    fieldFill = Color.White.copy(alpha = 0.70f),
)

fun NoteBuddyColors.speaker(id: Int): Color = speakers[Math.floorMod(id, speakers.size)]

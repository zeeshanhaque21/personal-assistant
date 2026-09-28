package app.notebuddy.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.notebuddy.R

@OptIn(ExperimentalTextApi::class)
private fun manrope(weight: Int) = Font(
    R.font.manrope_variable,
    weight = FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

val Manrope = FontFamily(
    manrope(400),
    manrope(500),
    manrope(600),
    manrope(700),
    manrope(800),
)

private fun style(size: Int, line: Int, weight: Int, tracking: Double = 0.0) = TextStyle(
    fontFamily = Manrope,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    letterSpacing = tracking.em,
)

val NoteBuddyTypography = Typography(
    displayLarge = style(44, 50, 800, -0.02),
    displayMedium = style(38, 44, 800, -0.02),
    displaySmall = style(32, 38, 800, -0.02),
    headlineLarge = style(28, 34, 800, -0.015),
    headlineMedium = style(26, 32, 800, -0.015),
    headlineSmall = style(23, 30, 700, -0.01),
    titleLarge = style(20, 26, 700, -0.005),
    titleMedium = style(16, 22, 700),
    titleSmall = style(14, 20, 700),
    bodyLarge = style(16, 24, 500),
    bodyMedium = style(14, 20, 500),
    bodySmall = style(12, 16, 500, 0.005),
    labelLarge = style(14, 20, 700, 0.005),
    labelMedium = style(12, 16, 700, 0.02),
    labelSmall = style(11, 14, 700, 0.04),
)

/** Transcript body: slightly larger with airy leading for long reading. */
val TranscriptStyle = style(17, 28, 500)

/** Tabular figures so timers and percentages do not jitter. */
val NumericStyle = TextStyle(fontFeatureSettings = "tnum")

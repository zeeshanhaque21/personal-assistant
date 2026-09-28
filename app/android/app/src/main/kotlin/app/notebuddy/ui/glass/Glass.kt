package app.notebuddy.ui.glass

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import app.notebuddy.ui.theme.NoteBuddyColors
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Radius
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

private const val AURORA_PERIOD_MS = 90_000L

/** Shared blur state: the aurora and each screen's scrolling content register as sources. */
val LocalHazeState = staticCompositionLocalOf<HazeState> { error("HazeState not provided") }

/** Source layer order: aurora at the back, screen content above it. */
object HazeLayer {
    const val AURORA = 0f
    const val CONTENT = 1f
}

@Composable
fun rememberGlassBlurStyle(strong: Boolean = false): HazeBlurStyle {
    val c = NoteBuddyTheme.colors
    return remember(c, strong) {
        val tint = if (strong) c.glassBarTint.copy(alpha = (c.glassBarTint.alpha + 0.12f).coerceAtMost(0.94f)) else c.glassBarTint
        HazeBlurStyle {
            blurRadius(if (strong) 24.dp else 18.dp)
            noiseFactor(if (c.isDark) 0.06f else 0.04f)
            backgroundColor(c.backdropBase)
            colorEffects(listOf(HazeColorEffect.tint(tint)))
            fallbackColorEffect(HazeColorEffect.tint(tint.copy(alpha = 0.94f)))
        }
    }
}

/** Real backdrop blur of everything registered with [LocalHazeState], clipped to [shape]. */
@Composable
fun Modifier.frostedBlur(shape: Shape, strong: Boolean = false, edge: Boolean = true): Modifier {
    val c = NoteBuddyTheme.colors
    val state = LocalHazeState.current
    val style = rememberGlassBlurStyle(strong)
    return this
        .clip(shape)
        .hazeBlur(input = HazeInput.Sources(state), style = style)
        .then(if (edge) Modifier.border(1.dp, glassEdge(c), shape) else Modifier)
}

fun glassEdge(c: NoteBuddyColors): Brush = Brush.verticalGradient(listOf(c.glassEdgeTop, c.glassEdgeBottom))

/** Frosted card surface: translucent fill, 1 dp light edge, soft layered shadow. */
@Composable
fun Modifier.glassSurface(
    shape: Shape = RoundedCornerShape(Radius.l),
    fill: Color = NoteBuddyTheme.colors.glassFill,
    elevated: Boolean = true,
): Modifier {
    val c = NoteBuddyTheme.colors
    val shadowed = if (elevated) {
        this
            .dropShadow(shape, Shadow(radius = 24.dp, color = c.shadow, offset = DpOffset(0.dp, 10.dp)))
            .dropShadow(shape, Shadow(radius = 4.dp, color = c.shadow.copy(alpha = c.shadow.alpha * 0.5f), offset = DpOffset(0.dp, 1.dp)))
    } else {
        this
    }
    return shadowed
        .clip(shape)
        .background(fill)
        .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (c.isDark) 0.035f else 0.20f), Color.Transparent)))
        .border(1.dp, glassEdge(c), shape)
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(Radius.l),
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    /** Replaces the spoken content of the whole card; applied after the click modifier. */
    a11yLabel: String? = null,
    contentPadding: PaddingValues = PaddingValues(Space.l),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .glassSurface(shape)
            .then(
                if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick) else Modifier,
            )
            .then(if (a11yLabel != null) Modifier.clearAndSetSemantics { contentDescription = a11yLabel } else Modifier)
            .padding(contentPadding),
        content = content,
    )
}

/** Inner, flatter glass well for grouping inside a card or bar. */
@Composable
fun GlassWell(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(Radius.m), content: @Composable BoxScope.() -> Unit) {
    val c = NoteBuddyTheme.colors
    Box(
        modifier
            .clip(shape)
            .background(c.fieldFill)
            .border(1.dp, c.divider, shape),
        content = content,
    )
}

/**
 * Slow aurora: three soft color fields drifting on long Lissajous paths. Drawn in the draw phase
 * only, so it never recomposes. Static when the user turned animations off.
 */
@Composable
fun AuroraBackdrop(modifier: Modifier = Modifier) {
    val c = NoteBuddyTheme.colors
    val t = remember { mutableFloatStateOf(0.18f) }
    val reduce = NoteBuddyTheme.reduceMotion
    // The drift is ~1 px per 200 ms, so 5 fps looks continuous while sparing the CPU and the blur
    // passes that re-run whenever the aurora changes. withFrameMillis suspends while the window is
    // not drawing, so this stops in the background.
    LaunchedEffect(reduce) {
        if (reduce) return@LaunchedEffect
        val start = withFrameMillis { it } - (t.floatValue * AURORA_PERIOD_MS).toLong()
        while (true) {
            val now = withFrameMillis { it }
            t.floatValue = ((now - start) % AURORA_PERIOD_MS) / AURORA_PERIOD_MS.toFloat()
            delay(200)
        }
    }
    Canvas(modifier.fillMaxSize()) {
        drawRect(c.backdropBase)
        val phase = t.floatValue * 2f * PI.toFloat()
        val w = size.width
        val h = size.height
        val strength = if (c.isDark) 0.62f else 0.85f
        val blobs = listOf(
            Triple(Offset(w * (0.18f + 0.16f * sin(phase)), h * (0.12f + 0.07f * cos(phase * 2f))), w * 0.95f, c.aurora[0]),
            Triple(Offset(w * (0.92f + 0.10f * cos(phase)), h * (0.42f + 0.10f * sin(phase))), w * 0.85f, c.aurora[1]),
            Triple(Offset(w * (0.30f + 0.20f * sin(phase + 1.7f)), h * (0.88f + 0.05f * cos(phase * 2f + 0.5f))), w * 0.90f, c.aurora[2]),
        )
        for ((center, radius, color) in blobs) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to color.copy(alpha = strength),
                    0.55f to color.copy(alpha = strength * 0.35f),
                    1f to color.copy(alpha = 0f),
                    center = center,
                    radius = radius,
                ),
                radius = radius,
                center = center,
            )
        }
    }
}

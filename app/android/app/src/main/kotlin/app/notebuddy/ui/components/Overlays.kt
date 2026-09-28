package app.notebuddy.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.notebuddy.ui.glass.frostedBlur
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Radius
import app.notebuddy.ui.theme.Space
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** In-window bottom sheets so they can blur the live screen behind them. */
@Stable
class SheetController {
    var content: (@Composable ColumnScope.() -> Unit)? by mutableStateOf(null)
        private set

    fun show(content: @Composable ColumnScope.() -> Unit) {
        this.content = content
    }

    fun hide() {
        content = null
    }
}

val LocalSheets = staticCompositionLocalOf { SheetController() }

@Composable
fun SheetHost(controller: SheetController) {
    val visible = controller.content != null
    var last by remember { mutableStateOf(controller.content) }
    controller.content?.let { last = it }
    val reduce = NoteBuddyTheme.reduceMotion
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(if (reduce) 0 else 220)), exit = fadeOut(tween(if (reduce) 0 else 180))) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(NoteBuddyTheme.colors.scrim)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = "Close") { controller.hide() },
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reduce) fadeIn(tween(0)) else slideInVertically(spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
            exit = if (reduce) fadeOut(tween(0)) else slideOutVertically(tween(220)) { it } + fadeOut(tween(200)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = Space.xs, vertical = Space.xs)
                    .frostedBlur(RoundedCornerShape(Radius.xl), strong = true)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .verticalScroll(rememberScrollState())
                    .padding(start = Space.xl, end = Space.xl, top = Space.s, bottom = Space.xl),
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(NoteBuddyTheme.colors.textSecondary.copy(alpha = 0.4f)),
                )
                Spacer(Modifier.height(Space.l))
                last?.invoke(this)
            }
        }
    }
    BackHandler(visible) { controller.hide() }
}

@Composable
fun SheetTitle(title: String, body: String? = null) {
    Text(title, style = MaterialTheme.typography.titleLarge, color = NoteBuddyTheme.colors.textPrimary, modifier = Modifier.semantics { heading() })
    if (body != null) {
        Spacer(Modifier.height(Space.xs))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = NoteBuddyTheme.colors.textSecondary)
    }
    Spacer(Modifier.height(Space.l))
}

/** Root-level message bar. Screens call `LocalMessenger.current.show("...")`. */
class Messenger(private val host: SnackbarHostState, private val scope: CoroutineScope) {
    fun show(message: String) {
        scope.launch {
            host.currentSnackbarData?.dismiss()
            host.showSnackbar(message)
        }
    }
}

val LocalMessenger = staticCompositionLocalOf<Messenger> { error("Messenger not provided") }

@Composable
fun GlassSnackbar(data: SnackbarData) {
    Row(
        Modifier
            .padding(horizontal = Space.gutter, vertical = Space.xs)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .frostedBlur(RoundedCornerShape(Radius.m), strong = true)
            .heightIn(min = 52.dp)
            .padding(horizontal = Space.l, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(data.visuals.message, style = MaterialTheme.typography.bodyMedium, color = NoteBuddyTheme.colors.textPrimary)
    }
}

/**
 * Frosted top bar spanning the status bar. Title row plus optional extra content below it.
 */
@Composable
fun GlassTopBar(
    modifier: Modifier = Modifier,
    navigation: (@Composable () -> Unit)? = null,
    title: (@Composable RowScope.() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
    below: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            // Drawn over the full-screen list, so without this TalkBack would reach it last.
            .semantics {
                isTraversalGroup = true
                traversalIndex = -1f
            }
            .frostedBlur(RoundedCornerShape(bottomStart = Radius.xl, bottomEnd = Radius.xl))
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = if (navigation != null) Space.xs else Space.gutter, end = Space.s, top = Space.xs, bottom = Space.s),
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            if (navigation != null) {
                navigation()
                Spacer(Modifier.width(Space.xs))
            }
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { title?.invoke(this) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xxs)) { actions?.invoke(this) }
        }
        if (below != null) {
            Column(Modifier.padding(start = if (navigation != null) Space.s else 0.dp, end = Space.xs)) { below() }
        }
    }
}

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.headlineMedium, color = NoteBuddyTheme.colors.textPrimary, modifier = modifier.semantics { heading() })
}

@Composable
fun MessageState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    tint: Color = NoteBuddyTheme.colors.accent,
    actions: @Composable ColumnScope.() -> Unit = {},
) {
    val c = NoteBuddyTheme.colors
    Column(
        modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(Space.l))
        Text(title, style = MaterialTheme.typography.titleLarge, color = c.textPrimary, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(Space.xs))
        Text(body, style = MaterialTheme.typography.bodyLarge, color = c.textSecondary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(Space.xl))
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.s), content = actions)
    }
}

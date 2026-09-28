package app.notebuddy.ui.nav

import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import app.notebuddy.ui.theme.NoteBuddyTheme

private val NoteBounds = BoundsTransform { _, _ -> spring(dampingRatio = 0.9f, stiffness = 420f) }

/** Container transform from a note card to the note detail screen. No-op when motion is reduced. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedNoteBounds(uid: String, shape: Shape): Modifier {
    if (NoteBuddyTheme.reduceMotion) return this
    val shared = LocalSharedScope.current ?: return this
    val anim = LocalNavAnimatedScope.current ?: return this
    return with(shared) {
        this@sharedNoteBounds.sharedBounds(
            sharedContentState = rememberSharedContentState("note-$uid"),
            animatedVisibilityScope = anim,
            enter = fadeIn(tween(260, delayMillis = 60)),
            exit = fadeOut(tween(160)),
            boundsTransform = NoteBounds,
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
            clipInOverlayDuringTransition = OverlayClip(shape),
        )
    }
}

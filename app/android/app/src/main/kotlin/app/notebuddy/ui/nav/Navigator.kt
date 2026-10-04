package app.notebuddy.ui.nav

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.staticCompositionLocalOf

sealed interface Route {
    val key: String

    data object Home : Route { override val key = "home" }
    data object Record : Route { override val key = "record" }
    data object Device : Route { override val key = "device" }
    data object Settings : Route { override val key = "settings" }
    data object About : Route { override val key = "about" }
    data object LearnedCorrections : Route { override val key = "learned-corrections" }
    data object Pair : Route { override val key = "pair" }
    data object SpeakerLibrary : Route { override val key = "speakers" }
    data class Note(val uid: String) : Route { override val key = "note:$uid" }

    val isTab: Boolean get() = this == Home || this == Record || this == Device || this == Settings

    companion object {
        fun parse(key: String): Route? = when {
            key == "home" -> Home
            key == "record" -> Record
            key == "device" -> Device
            key == "settings" -> Settings
            key == "about" -> About
            key == "learned-corrections" -> LearnedCorrections
            key == "pair" -> Pair
            key == "speakers" -> SpeakerLibrary
            key.startsWith("note:") -> Note(key.removePrefix("note:"))
            else -> null
        }
    }
}

enum class NavKind { Push, Pop, Tab }

@Stable
class Navigator(initial: List<Route>) {
    val stack = mutableStateListOf<Route>().apply { addAll(initial.ifEmpty { listOf(Route.Home) }) }
    var kind by mutableStateOf(NavKind.Tab)
        private set

    val current: Route get() = stack.last()

    /** The tab that owns the current screen, for the bottom bar highlight. */
    val currentTab: Route get() = stack.lastOrNull { it.isTab } ?: Route.Home

    fun push(route: Route) {
        if (current == route) return
        kind = NavKind.Push
        stack.add(route)
    }

    fun pop(): Boolean {
        if (stack.size <= 1) return false
        kind = if (stack[stack.size - 2].isTab && current.isTab) NavKind.Tab else NavKind.Pop
        stack.removeAt(stack.lastIndex)
        return true
    }

    /** Tabs keep Home as the base so system back from Device or Settings lands on Home. */
    fun selectTab(tab: Route) {
        if (current == tab) return
        kind = NavKind.Tab
        stack.clear()
        stack.add(Route.Home)
        if (tab != Route.Home) stack.add(tab)
    }

    /** Replace the whole stack, used by debug deep links. */
    fun reset(routes: List<Route>) {
        kind = NavKind.Tab
        stack.clear()
        stack.addAll(routes.ifEmpty { listOf(Route.Home) })
    }

    companion object {
        val Saver: Saver<Navigator, List<String>> = Saver(
            save = { nav -> nav.stack.map { it.key } },
            restore = { keys -> Navigator(keys.mapNotNull(Route::parse)) },
        )

        /** Home plus the requested route, so back always leads somewhere sensible. */
        fun stackFor(route: Route): List<Route> = when {
            route == Route.Home -> listOf(Route.Home)
            route.isTab -> listOf(Route.Home, route)
            route == Route.About -> listOf(Route.Home, Route.Settings, Route.About)
            route == Route.SpeakerLibrary -> listOf(Route.Home, Route.Settings, Route.SpeakerLibrary)
            else -> listOf(Route.Home, route)
        }
    }
}

val LocalNavigator = staticCompositionLocalOf<Navigator> { error("Navigator not provided") }

@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = staticCompositionLocalOf<SharedTransitionScope?> { null }
val LocalNavAnimatedScope = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }

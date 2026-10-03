package app.notebuddy.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.notebuddy.NoteBuddyApp
import app.notebuddy.DebugControls
import app.notebuddy.DebugLink
import app.notebuddy.domain.NoteBuddyServices
import app.notebuddy.ui.components.GlassSnackbar
import app.notebuddy.ui.components.LocalMessenger
import app.notebuddy.ui.components.LocalSheets
import app.notebuddy.ui.components.Messenger
import app.notebuddy.ui.components.SheetController
import app.notebuddy.ui.components.SheetHost
import app.notebuddy.ui.device.DeviceScreen
import app.notebuddy.ui.glass.AuroraBackdrop
import app.notebuddy.ui.glass.HazeLayer
import app.notebuddy.ui.glass.LocalHazeState
import app.notebuddy.ui.glass.frostedBlur
import app.notebuddy.ui.home.HomeScreen
import app.notebuddy.ui.nav.LocalNavAnimatedScope
import app.notebuddy.ui.nav.LocalNavigator
import app.notebuddy.ui.nav.LocalSharedScope
import app.notebuddy.ui.nav.NavKind
import app.notebuddy.ui.nav.Navigator
import app.notebuddy.ui.nav.Route
import app.notebuddy.ui.note.NoteDetailScreen
import app.notebuddy.ui.onboarding.OnboardingFlow
import app.notebuddy.ui.onboarding.PairScreen
import app.notebuddy.ui.record.RecordScreen
import app.notebuddy.ui.settings.AboutScreen
import app.notebuddy.ui.settings.LearnedCorrectionsScreen
import app.notebuddy.ui.settings.EngineUnavailableScreen
import app.notebuddy.ui.settings.SettingsScreen
import app.notebuddy.ui.theme.NoteBuddyTheme
import app.notebuddy.ui.theme.Space
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

val LocalServices = staticCompositionLocalOf<NoteBuddyServices> { error("NoteBuddyServices not provided") }

/** Height of the floating tab bar including its bottom margin, excluding the gesture inset. */
val TabBarSpace: Dp = 64.dp + Space.s * 2

/** Bottom padding for scrolling content on tab screens so the last item clears the tab bar. */
@Composable
fun tabContentBottomPadding(): Dp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + TabBarSpace + Space.s

private const val PREFS = "note_buddy_ui"
private const val KEY_ONBOARDED = "onboarded"

@Composable
fun NoteBuddyRoot(app: NoteBuddyApp, debugLink: DebugLink?) {
    NoteBuddyTheme {
        val haze = rememberHazeState()
        CompositionLocalProvider(LocalHazeState provides haze) {
            Box(Modifier.fillMaxSize()) {
                AuroraBackdrop(Modifier.hazeSource(haze, zIndex = HazeLayer.AURORA))
                var services by remember { mutableStateOf(app.services()) }
                services.fold(
                    onSuccess = { AppContent(it, debugLink) },
                    onFailure = { EngineUnavailableScreen(error = it, onRetry = { services = app.services() }) },
                )
            }
        }
    }
}

@Composable
private fun AppContent(services: NoteBuddyServices, debugLink: DebugLink?) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var onboarded by rememberSaveable { mutableStateOf(prefs.getBoolean(KEY_ONBOARDED, false)) }
    var onboardingStart by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(debugLink) {
        val link = debugLink ?: return@LaunchedEffect
        link.stage?.let { (services as? DebugControls)?.stage(it) }
        if (link.onboardingStep != null) {
            onboardingStart = link.onboardingStep
            onboarded = false
        } else if (link.route != null) {
            onboarded = true
        }
    }
    CompositionLocalProvider(LocalServices provides services) {
        AnimatedContent(
            targetState = onboarded,
            transitionSpec = { fadeIn(tween(400)) togetherWith fadeOut(tween(250)) },
            label = "onboarding",
        ) { done ->
            if (done) {
                MainShell(debugLink)
            } else {
                OnboardingFlow(
                    startStep = onboardingStart,
                    onFinish = {
                        prefs.edit().putBoolean(KEY_ONBOARDED, true).apply()
                        onboarded = true
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun MainShell(debugLink: DebugLink?) {
    val nav = rememberSaveable(saver = Navigator.Saver) { Navigator(listOf(Route.Home)) }
    val sheets = remember { SheetController() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val messenger = remember { Messenger(snackbar, scope) }
    val reduce = NoteBuddyTheme.reduceMotion

    LaunchedEffect(debugLink) {
        debugLink?.route?.let { nav.reset(Navigator.stackFor(it)) }
    }

    BackHandler(nav.stack.size > 1) { nav.pop() }

    CompositionLocalProvider(
        LocalNavigator provides nav,
        LocalSheets provides sheets,
        LocalMessenger provides messenger,
    ) {
        Box(Modifier.fillMaxSize()) {
            SharedTransitionLayout {
                AnimatedContent(
                    targetState = nav.current,
                    contentKey = { it.key },
                    transitionSpec = {
                        val spec = if (reduce) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            when (nav.kind) {
                                NavKind.Tab -> fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(160))
                                NavKind.Push -> if (targetState is Route.Note) {
                                    fadeIn(tween(200)) togetherWith fadeOut(tween(200))
                                } else {
                                    (slideInHorizontally(spring(stiffness = Spring.StiffnessMediumLow)) { it / 3 } + fadeIn(tween(220))) togetherWith
                                        (slideOutHorizontally(tween(260)) { -it / 10 } + fadeOut(tween(180)))
                                }
                                NavKind.Pop -> if (initialState is Route.Note) {
                                    fadeIn(tween(200)) togetherWith fadeOut(tween(200))
                                } else {
                                    (slideInHorizontally(tween(260)) { -it / 10 } + fadeIn(tween(220))) togetherWith
                                        (slideOutHorizontally(spring(stiffness = Spring.StiffnessMediumLow)) { it / 3 } + fadeOut(tween(180)))
                                }
                            }
                        }
                        spec.using(SizeTransform(clip = false))
                    },
                    label = "nav",
                ) { route ->
                    CompositionLocalProvider(
                        LocalSharedScope provides this@SharedTransitionLayout,
                        LocalNavAnimatedScope provides this,
                    ) {
                        when (route) {
                            Route.Home -> HomeScreen()
                            Route.Record -> RecordScreen()
                            Route.Device -> DeviceScreen()
                            Route.Settings -> SettingsScreen()
                            Route.About -> AboutScreen()
                            Route.LearnedCorrections -> LearnedCorrectionsScreen()
                            Route.SpeakerLibrary -> app.notebuddy.ui.settings.SpeakerLibraryScreen()
                            Route.Pair -> PairScreen(onDone = { nav.pop() })
                            is Route.Note -> NoteDetailScreen(route.uid)
                        }
                    }
                }
            }

            val showTabs = nav.current.isTab
            AnimatedVisibility(
                visible = showTabs,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = if (reduce) fadeIn(tween(0)) else slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
                exit = if (reduce) fadeOut(tween(0)) else slideOutVertically(tween(200)) { it } + fadeOut(tween(160)),
            ) {
                // Content dissolves into the backdrop under and below the floating bar, so nothing
                // sharp collides with the gesture handle. The bar blurs the sources, not this scrim.
                val base = NoteBuddyTheme.colors.backdropBase
                Box(
                    Modifier.semantics {
                        isTraversalGroup = true
                        traversalIndex = 1f
                    },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + TabBarSpace + Space.xl)
                            .background(Brush.verticalGradient(0f to base.copy(alpha = 0f), 0.45f to base.copy(alpha = 0.78f), 1f to base.copy(alpha = 0.96f))),
                    )
                    TabBar(current = nav.currentTab, onSelect = nav::selectTab)
                }
            }

            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = if (showTabs) TabBarSpace else 96.dp),
                snackbar = { GlassSnackbar(it) },
            )

            SheetHost(sheets)
        }
    }
}

private data class TabSpec(val route: Route, val label: String, val icon: ImageVector)

private val Tabs = listOf(
    TabSpec(Route.Home, "Notes", Icons.Rounded.GraphicEq),
    TabSpec(Route.Record, "Record", Icons.Rounded.Mic),
    TabSpec(Route.Device, "Device", Icons.Rounded.Memory),
    TabSpec(Route.Settings, "Settings", Icons.Rounded.Tune),
)

@Composable
private fun TabBar(current: Route, onSelect: (Route) -> Unit) {
    val c = NoteBuddyTheme.colors
    Row(
        Modifier
            .navigationBarsPadding()
            .padding(horizontal = Space.xxl, vertical = Space.s)
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .frostedBlur(CircleShape)
            .padding(6.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (tab in Tabs) {
            val selected = tab.route == current
            Column(
                Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .clip(CircleShape)
                    .background(if (selected) c.accentSoft else Color.Transparent)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(tab.route) })
                    .padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(tab.icon, contentDescription = null, tint = if (selected) c.accent else c.textSecondary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.height(2.dp))
                Text(
                    tab.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) c.textPrimary else c.textSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

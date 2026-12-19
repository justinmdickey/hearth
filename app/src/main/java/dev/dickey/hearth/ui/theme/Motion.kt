package dev.dickey.hearth.ui.theme

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.navigation.NavBackStackEntry

/** Stereo's motion language (same numbers as Stereo's Motion.kt). */
object Motion {
    const val QUICK = 120
    const val STANDARD = 180
    /** Pages sliding in, overlays sliding up. */
    const val PAGE = 300
    /** Pages and overlays leaving (pop, dismiss). */
    const val EXIT = 250

    val Enter: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val Exit: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val Standard: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** How far the page underneath shifts left (fraction of width) while a page covers it. */
    const val PARALLAX = 0.28f
    /** Black scrim alpha on the page underneath at the end of a push. */
    const val DIM = 0.30f

    fun <T> enterSpec(): FiniteAnimationSpec<T> = tween(PAGE, easing = Enter)
    fun <T> exitSpec(): FiniteAnimationSpec<T> = tween(EXIT, easing = Exit)
}

/** The four bottom tabs, left to right. */
val TabRoutes = listOf("chat", "artifacts", "brain", "settings")

/** +1 when moving to a tab on the right, -1 to the left; null unless both ends are bottom tabs. */
fun tabSlideDir(from: String?, to: String?): Int? {
    val a = TabRoutes.indexOf(from)
    val b = TabRoutes.indexOf(to)
    return if (a < 0 || b < 0 || a == b) null else if (b > a) 1 else -1
}

// Tab to tab slides by direction (same as Stereo). Everything else is a push: the new page from the right, the old one
// shifts left 28 % and dims; pop is the exact reverse. Pages are opaque and never scale or fade.
fun AnimatedContentTransitionScope<NavBackStackEntry>.pageEnter(): EnterTransition =
    tabSlideDir(initialState.destination.route, targetState.destination.route)
        ?.let { dir -> slideInHorizontally(Motion.enterSpec()) { w -> dir * w } } ?: slideInHorizontally(Motion.enterSpec()) { w -> w }
fun AnimatedContentTransitionScope<NavBackStackEntry>.pageExit(): ExitTransition =
    tabSlideDir(initialState.destination.route, targetState.destination.route)
        ?.let { dir -> slideOutHorizontally(Motion.enterSpec()) { w -> -dir * w } } ?: slideOutHorizontally(Motion.enterSpec()) { w -> -(w * Motion.PARALLAX).toInt() }
fun AnimatedContentTransitionScope<NavBackStackEntry>.pagePopEnter(): EnterTransition =
    tabSlideDir(initialState.destination.route, targetState.destination.route)
        ?.let { dir -> slideInHorizontally(Motion.exitSpec()) { w -> dir * w } } ?: slideInHorizontally(Motion.exitSpec()) { w -> -(w * Motion.PARALLAX).toInt() }
fun AnimatedContentTransitionScope<NavBackStackEntry>.pagePopExit(): ExitTransition =
    tabSlideDir(initialState.destination.route, targetState.destination.route)
        ?.let { dir -> slideOutHorizontally(Motion.exitSpec()) { w -> -dir * w } } ?: slideOutHorizontally(Motion.exitSpec()) { w -> w }

/** Every page: an opaque background plus a scrim that fades in while another page covers it (same transition, so it follows the back gesture). */
@Composable
fun AnimatedContentScope.Page(content: @Composable () -> Unit) {
    val dim by transition.animateFloat(transitionSpec = { tween(Motion.PAGE, easing = Motion.Enter) }, label = "pageDim") {
        if (it == EnterExitState.PostExit) Motion.DIM else 0f
    }
    Box(
        Modifier.fillMaxSize().background(Hearth.colors.background).drawWithContent {
            drawContent()
            if (dim > 0f) drawRect(Color.Black.copy(alpha = dim))
        },
    ) { content() }
}

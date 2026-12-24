package dev.dickey.hearth.feature.inbox

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow

/** What the [TapGuard]s of a page share: the clock, and what lies over the rows now. */
internal class Taps(val uptime: () -> Long, val landed: (PointerInputChange) -> Long, val over: () -> Any)

/** A tap target of a row: [modifier] goes before its `clickable`, [onClick] into it. */
internal class Target(val modifier: Modifier, val onClick: () -> Unit)

/** Where the command of a row is. */
internal class Whole {
    var at: LayoutCoordinates? = null
    /** Some of it is in view: the list it scrolls in has not taken it away altogether. As [look] last found it. */
    var inView = false
        private set
    /** Not while composing: there it would be the place from the layout before. */
    fun look(): Boolean {
        val p = at?.takeIf { it.isAttached }
        val seen = p?.boundsInWindow()
        inView = p != null && seen != null && seen.height >= 1f && seen.width >= 1f
        return inView
    }
}

/**
 * [act] runs if [what] the tap acts on is what was drawn under the finger when it went down and had been there for a
 * moment; else nothing happens. [command] = what has to be in view for it.
 */
@Composable
internal fun Taps.target(what: Any, command: Whole? = null, act: () -> Unit): Target {
    val guard = remember { TapGuard<Any>() }
    // Looked at when it is drawn and again when a finger comes down: what lies over the rows can go in between.
    val see = { guard.shown(Triple(what, over(), command?.inView), uptime()) }
    see()
    // Not read while composing: that would compose again for every new [see], without end.
    val latest by rememberUpdatedState(see)
    val look = { command?.look(); latest() }
    val time by rememberUpdatedState(uptime)
    val cameDown by rememberUpdatedState(landed)
    val modifier = Modifier.onGloballyPositioned { look(); guard.place(it.positionInWindow() to it.boundsInWindow(), time()) }.pointerInput(guard) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                e.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { look(); guard.down(cameDown(it)) }
                // The click itself comes between the two passes.
                if (e.changes.none { it.pressed }) { awaitPointerEvent(PointerEventPass.Final); guard.up() }
            }
        }
    }
    return Target(modifier) { look(); if (guard.tapped(time()) != null && command?.inView != false) act() }
}

/** The clock of the guarded buttons outside the Inbox: a test sets its own. */
internal class TapClock(val uptime: () -> Long, val landed: (PointerInputChange) -> Long)
internal val LocalTapClock = staticCompositionLocalOf { TapClock({ android.os.SystemClock.uptimeMillis() }, { it.uptimeMillis }) }

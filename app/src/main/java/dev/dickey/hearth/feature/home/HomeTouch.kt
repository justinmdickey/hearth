package dev.dickey.hearth.feature.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import dev.dickey.hearth.feature.inbox.TapClock

/**
 * Home and the side menu change by themselves: the assistant lays them out anew, a chat comes to the top. While a finger is on one nothing
 * of it moves ([hold]), and a tap that came down less than [guardMs] after a change does nothing: what it hit was not there yet when the
 * person aimed. [owner] = whose it is, the profile: another one's never waits. [standing] = what stands where. [first] = the first drawing counts as a change.
 */
open class Touch<T : Any>(private val owner: (T) -> Any?, private val standing: (T) -> Any, private val first: Boolean = true, private val guardMs: Long = 400) {
    private var down by mutableStateOf(false)
    private var held: T? = null
    private var stands: Any? = null
    private var since: Long? = null
    private var early = false

    /** What to draw for [new]: that, or what the finger is on. */
    fun hold(new: T): T { val old = held; return if (down && old != null && owner(old) == owner(new)) old else new.also { held = it } }

    /** [now] = the time at which [ui] is on the screen. */
    fun drawn(ui: T, now: Long) { val s = standing(ui); if (s != stands) { if (first || stands != null) since = now; stands = s } }
    fun press(at: Long) { if (!down) { early = since?.let { at - it < guardMs } == true; down = true } }
    /** After the click of the same finger. */
    fun lift() { down = false; early = false }
    /** May a tap that comes now act? A screen reader has no finger, and names what it opens. */
    val counts: Boolean get() = !early
}

/** What a part is to a finger: new values in a live card leave it the same one. */
private fun stands(s: HomeSection): Any = if (s is HomeSection.Card && s.live != null) listOf(s.id, s.title, s.live.id) else s

/** What stands where on Home: a time that moves on ("5 min ago") changes nothing of that, and new values in a live card do not either. */
class HomeTouch : Touch<HomeUi>({ it.state.profile }, { u -> listOf(u.state.profile, u.state.shown?.sections?.map(::stands), homeProblem(u.state), u.inbox?.map { listOf(it.key, it.title, it.second) }, u.projects?.map { it.id to it.name }, u.chats.map { it.id to it.title }) })

/** The side menu's arrangement and whose it is. What comes and goes in its lists is as it always was. */
data class MenuNow(val profile: String?, val menu: MenuLayout?)
class MenuTouch : Touch<MenuNow>({ it.profile }, { listOf(it.menu) }, first = false)

/** The cards of a project's page, over its chats and all the rest. Null = not read yet. */
data class PageNow(val project: String?, val cards: List<HomeSection.Card>?)
class PageTouch : Touch<PageNow>({ it.project }, { p -> listOf(p.project, p.cards?.map(::stands)) }, first = false)

/** Tells [touch] of every finger on this. [drop] = a tap that came too early does not reach what it hit. */
internal fun Modifier.touched(touch: Touch<*>, clock: TapClock, drop: Boolean = false): Modifier = pointerInput(touch) {
    try {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                e.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { touch.press(clock.landed(it)) }
                if (drop && !touch.counts) e.changes.forEach { it.consume() }
                // The click itself comes between the two passes.
                if (e.changes.none { it.pressed }) { awaitPointerEvent(PointerEventPass.Final); touch.lift() }
            }
        }
    } finally { touch.lift() }
}

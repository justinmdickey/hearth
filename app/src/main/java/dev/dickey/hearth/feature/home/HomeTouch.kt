package dev.dickey.hearth.feature.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Home changes by itself: the assistant lays it out anew, a chat comes to the top. While a finger is on it nothing does ([hold]),
 * and a tap that came down less than [guardMs] after a change does nothing: what it hit was not there yet when the person aimed.
 */
class HomeTouch(private val guardMs: Long = 400) {
    private var down by mutableStateOf(false)
    private var held: HomeUi? = null
    private var stands: Any? = null
    private var since = 0L
    private var early = false

    /** What to draw for [new]: that, or what the finger is on. Another profile never waits. */
    fun hold(new: HomeUi): HomeUi { val old = held; return if (down && old != null && old.state.profile == new.state.profile) old else new.also { held = it } }

    /** [ui] is on the screen at [now]. */
    fun drawn(ui: HomeUi, now: Long) { val s = standing(ui); if (s != stands) { stands = s; since = now } }
    fun press(at: Long) { if (!down) { early = at - since < guardMs; down = true } }
    /** After the click of the same finger. */
    fun lift() { down = false; early = false }
    /** May a tap that comes now act? A screen reader has no finger, and names what it opens. */
    val counts: Boolean get() = !early

    /** What stands where: a time that moves on ("5 min ago") changes nothing of that. */
    private fun standing(u: HomeUi): Any = listOf(u.state.profile, u.state.shown?.sections, homeProblem(u.state), u.inbox?.map { listOf(it.key, it.title, it.second) }, u.projects?.map { it.id to it.name }, u.chats.map { it.id to it.title })
}

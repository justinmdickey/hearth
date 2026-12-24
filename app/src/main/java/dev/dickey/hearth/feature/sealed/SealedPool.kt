package dev.dickey.hearth.feature.sealed

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.dickey.hearth.feature.chat.LinkGate
import dev.dickey.hearth.reply.BlockStore
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What a page looks like from outside. */
data class PageLook(val theme: PageTheme, val background: Int, val calm: Boolean, val fontScale: Float)

enum class SlotPhase {
    /** Not drawn yet: the calm lines, or the last picture. */ Waiting,
    /** On screen. */ Ready,
    /** It hung, crashed or broke the rules. */ Stopped,
    /** This phone cannot seal a page. */ Refused,
}

/** Something a page asked for that the app asks the person about. */
sealed interface Wish { data class Link(val url: String) : Wish; data class Words(val text: String) : Wish }

/** One page of a chat, running or not. It outlives the row it is drawn in. */
class PageSlot internal constructor(val key: String, val full: Boolean, start: Int?, slop: Float, side: Float, now: () -> Long) {
    var phase by mutableStateOf(SlotPhase.Waiting); internal set
    /** In dp; null until the page said so once. */
    var height by mutableStateOf(start); internal set
    var cut by mutableStateOf(false); internal set
    var live by mutableStateOf(false); internal set
    var picture by mutableStateOf<Bitmap?>(null); internal set
    var wish by mutableStateOf<Wish?>(null); internal set

    internal val keeper = HeightKeeper(if (full) PageWire.MAX_HEIGHT else HeightKeeper.MAX_INLINE, start, now)
    internal val tap = TapGate(slop, now)
    internal val drag = SideDrag(side)
    internal val gate = LinkGate(now)
    internal var title = ""; internal var html = ""; internal var draft = false; internal var stateId = key
    internal var web: RunningPage? = null
    /** The whole page, loading behind the draft that is still on screen. */
    internal var next: RunningPage? = null
    internal var webIsDraft = false
    internal var host: PageHost? = null
    internal var onScreen = false; internal var away = 0
    internal var touchedAt: Long? = null
    internal var settledAt: Long? = null
    internal var draftSent = ""; internal var draftDue = false
    internal var wordsClosedAt: Long? = null
    internal var faults = 0
    /** Its picture could not be taken: it had its turn all the same. */
    internal var noPicture = false
}

/** What a page asked to keep, and how tall it was: also after the app was closed. */
class PageMemory(private val blocks: BlockStore, private val main: Handler = Handler(Looper.getMainLooper())) {
    private val states = HashMap<String, String>()
    private val due = HashSet<String>()

    fun state(id: String): String? = states[id] ?: blocks.get("page:$id")
    fun keep(id: String, json: String) {
        states[id] = json
        if (due.add(id)) main.postDelayed({ write(id) }, 1_000)
    }
    /** The message got its place in the chat: from now on it is kept under that name. */
    fun move(from: String, to: String) { if (from != to && state(to) == null) state(from)?.let { keep(to, it) } }
    fun flush() = due.toList().forEach(::write)
    private fun write(id: String) { if (due.remove(id)) blocks.put("page:$id", states[id]) }

    fun height(key: String): Int? = blocks.get("page-h:$key")?.toIntOrNull()
    fun height(key: String, h: Int) { if (height(key) != h) blocks.put("page-h:$key", h.toString()) }
}

/** Starts a page. Throws when it cannot be sealed. */
typealias StartPage = (Context, document: String, policy: String, PageLook, onMessage: (PageMsg) -> Unit, onEnd: (PageEnd) -> Unit) -> RunningPage

/**
 * All sealed pages of one chat screen. At most [cap] run; the others are still pictures. Main thread only. [say]: words for the
 * message box, after a real tap.
 */
class SealedPool(
    private val context: Context, private val frame: PageFrame?, private val memory: PageMemory,
    private val canSeal: Boolean = SealKit.canSeal, private val cap: Int = LivePlan.CAP,
    private val run: StartPage = { c, doc, policy, look, msg, end -> SealedWeb(c, doc, policy, look.background, look.fontScale, msg, end) },
    private val say: (String) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val now = SystemClock::elapsedRealtime
    private val slots = LinkedHashMap<String, PageSlot>()
    private val blame = Blame(now)
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var look: PageLook? = null
    private var resumed = true
    private var closed = false
    private var planned = false
    private val pictures = object : LruCache<String, Bitmap>(Pictures.MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        override fun entryRemoved(evicted: Boolean, key: String, old: Bitmap, new: Bitmap?) { if (new == null) slots[key]?.picture = null }
    }

    /** The page shown large: its small self waits meanwhile. */
    var open by mutableStateOf<PageSlot?>(null); private set

    fun slot(key: String, full: Boolean = false): PageSlot = slots.getOrPut(key) {
        PageSlot(key, full, if (full) null else memory.height(heightKey(key)), slop, 3 * density, now).also { if (!canSeal || frame == null) it.phase = SlotPhase.Refused }
    }

    /** How many pages of the reply [msg] are drawn besides [key]. */
    fun others(msg: String, key: String) = slots.keys.count { it.startsWith("$msg#") && it != key && !slots.getValue(it).full }

    /** What [slot] shows. Called whenever any of it changes. */
    fun show(slot: PageSlot, title: String, html: String, draft: Boolean, stateId: String, look: PageLook) {
        if (closed) return
        val again = !draft && !slot.draft && slot.html.isNotEmpty() && slot.html != html
        memory.move(slot.stateId, stateId)
        slot.title = title; slot.html = html; slot.draft = draft; slot.stateId = stateId
        dress(look)
        if (again) { drop(slot); pictures.remove(slot.key); slot.noPicture = false; if (slot.phase == SlotPhase.Stopped) slot.phase = SlotPhase.Waiting }      // another page
        val web = slot.web
        if (web != null && slot.webIsDraft) { if (draft) sendDraft(slot) else if (slot.next == null) whole(slot) }
        plan()
    }

    private fun dress(to: PageLook) {
        val was = look; look = to
        if (was == null || was == to) return
        if (was.fontScale != to.fontScale) { slots.values.forEach { drop(it) }; pictures.evictAll(); return }
        if (was.background != to.background) pictures.evictAll()
        val text = Json0.short(buildJsonObject { put("v", 1); put("t", "theme"); put("theme", to.theme.json()); put("calm", to.calm) })
        slots.values.forEach { s -> listOfNotNull(s.web, s.next).forEach { it.view.setBackgroundColor(to.background); it.tell(text) } }
    }

    /** Where [slot] is: [away] in pixels from the middle of the screen. */
    fun place(slot: PageSlot, onScreen: Boolean, away: Int = 0) {
        val coarse = away / 200
        if (slot.onScreen == onScreen && slot.away == coarse) return
        slot.onScreen = onScreen; slot.away = coarse
        rouse(slot); plan()
    }

    fun resumed(on: Boolean) { resumed = on; slots.values.forEach(::rouse); if (on) plan() else memory.flush() }

    fun touched(slot: PageSlot) { slot.touchedAt = now(); slot.keeper.touched(); blame.busy(slot.key); if (!slot.live) plan() }

    fun again(slot: PageSlot) { if (slot.phase != SlotPhase.Stopped) return; slot.phase = SlotPhase.Waiting; slot.touchedAt = now(); plan() }

    fun enlarge(slot: PageSlot) {
        val big = slot("${slot.key}!", full = true)
        open = big
        drop(slot)
        show(big, slot.title, slot.html, false, slot.stateId, look ?: return)
    }

    fun shrink() { val big = open ?: return; open = null; drop(big); slots.remove(big.key); blame.forget(big.key); plan() }

    // ---- which run ----

    private fun plan() { if (planned || closed) return; planned = true; main.post { planned = false; if (!closed) settle() } }

    private fun settle() {
        val t = now()
        val able = slots.values.filter { (it.phase == SlotPhase.Waiting || it.phase == SlotPhase.Ready) && it.html.isNotEmpty() && (open == null || it.full || it.live) }
        val pick = LivePlan.pick(able.map { LivePlan.Spot(it.key, it.onScreen, it.away, it.live, it.picture != null || it.noPicture || (it.live && settled(it, t)), it.touchedAt) }, t, cap)
        able.filter { it.live && it.key !in pick }.forEach(::rest)
        if (resumed) able.filter { !it.live && it.key in pick && it.onScreen }.forEach(::start)
    }

    private fun settled(s: PageSlot, t: Long) = s.settledAt?.let { t - it >= SETTLE_MS } == true

    private fun start(slot: PageSlot) {
        val look = look ?: return
        blame.busy(slot.key)
        slot.live = true
        slot.webIsDraft = slot.draft
        slot.web = make(slot, slot.draft, look) ?: return
        attach(slot); rouse(slot)
    }

    /** The draft is complete: load the page as it is behind it, and change over when it has drawn itself. */
    private fun whole(slot: PageSlot) {
        blame.busy(slot.key)
        slot.next = make(slot, false, look ?: return) ?: return
        attach(slot); rouse(slot)
    }

    private fun make(slot: PageSlot, draft: Boolean, look: PageLook): RunningPage? {
        val f = frame ?: return null
        val start = PageStart(look.theme, look.calm, draft, memory.state(slot.stateId), slot.title)
        lateinit var web: RunningPage
        return try {
            web = run(context, f.document(start, slot.html), if (draft) f.draftPolicy else f.policy, look, { heard(slot, web, it) }, { ended(slot, web, it) })
            web
        } catch (_: Throwable) { drop(slot); slot.phase = SlotPhase.Refused; null }
    }

    /** Off, with a picture to stand in for it. */
    private fun rest(slot: PageSlot) {
        val b = if (slot.phase == SlotPhase.Ready && !slot.webIsDraft && !slot.full) look?.let { slot.web?.picture(it.background) } else null
        drop(slot)
        if (b != null) { pictures.put(slot.key, b); if (pictures.get(slot.key) != null) slot.picture = b }
        slot.noPicture = slot.picture == null
    }

    private fun drop(slot: PageSlot) {
        slot.web?.end(); slot.next?.end(); slot.web = null; slot.next = null
        slot.live = false; slot.settledAt = null; slot.draftSent = ""; slot.wish = null
        if (slot.phase == SlotPhase.Ready) slot.phase = SlotPhase.Waiting
    }

    // ---- what they say ----

    private fun heard(slot: PageSlot, web: RunningPage, msg: PageMsg) {
        if (web !== slot.web && web !== slot.next) return
        when (msg) {
            is PageMsg.Height -> tall(slot, web, msg.h)
            is PageMsg.State -> if (!slot.draft && !(web === slot.web && slot.webIsDraft)) memory.keep(slot.stateId, msg.json)
            is PageMsg.Say -> say(slot, msg.text)
            is PageMsg.Link -> if (slot.wish == null) {
                val tapped = slot.tap.take()
                if (tapped) slot.gate.touched()
                if ((tapped || spoken()) && slot.gate.offer(msg.url, gesture = true, mainFrame = true)) slot.wish = Wish.Link(msg.url)
            }
            PageMsg.Hold -> slot.drag.hold()
            is PageMsg.Fault -> slot.faults++
            PageMsg.TooMuch -> {}
        }
    }

    private fun say(slot: PageSlot, text: String) {
        if (slot.tap.take()) { if (slot.full) shrink(); say(text); return }
        // A screen reader presses a button without a finger the app could see: then the person is asked.
        if (spoken() && slot.wish == null && slot.wordsClosedAt?.let { now() - it >= LinkGate.QUIET_MS } != false) slot.wish = Wish.Words(text)
    }

    fun answer(slot: PageSlot, yes: Boolean) {
        val w = slot.wish ?: return
        slot.wish = null
        if (w is Wish.Link) slot.gate.closed() else slot.wordsClosedAt = now()
        if (yes && w is Wish.Words) { if (slot.full) shrink(); say(w.text) }
    }

    private fun spoken() = (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled == true

    private fun tall(slot: PageSlot, web: RunningPage, h: Int) {
        val first = web === slot.next || slot.phase != SlotPhase.Ready
        if (web === slot.next) { slot.web?.end(); slot.web = web; slot.next = null; slot.webIsDraft = false }
        if (slot.keeper.report(h, slot.webIsDraft)) { slot.height = slot.keeper.shown; slot.cut = slot.keeper.cut }
        if (!first) return
        slot.phase = SlotPhase.Ready
        if (slot.webIsDraft) { if (slot.draft) sendDraft(slot) else whole(slot) }
        else {
            slot.settledAt = now()
            // Others may be waiting for their first turn. The height by then is the one to remember.
            main.postDelayed({ if (slot.web === web) { if (!slot.full) slot.height?.let { memory.height(heightKey(slot.key), it) }; plan() } }, SETTLE_MS + 50)
        }
    }

    /** The whole text so far, at most ten times a second. */
    private fun sendDraft(slot: PageSlot) {
        if (slot.draftDue || slot.phase != SlotPhase.Ready || slot.draftSent == slot.html) return
        val text = slot.html
        if (slot.web?.tell(Json0.short(buildJsonObject { put("v", 1); put("t", "draft"); put("html", JsonPrimitive(text)) })) != true) return
        slot.draftSent = text; slot.draftDue = true
        main.postDelayed({ slot.draftDue = false; if (slot.draft && slot.webIsDraft) sendDraft(slot) }, DRAFT_MS)
    }

    private fun ended(slot: PageSlot, web: RunningPage, why: PageEnd) {
        if (web !== slot.web && web !== slot.next) return
        val card = if (why == PageEnd.Crashed) blame.ended(slot.key) else { blame.hung(slot.key); true }
        drop(slot)
        if (card) { slot.phase = SlotPhase.Stopped; if (slot.full) slot.height = null }
        plan()
    }

    // ---- the view ----

    internal fun attach(slot: PageSlot, host: PageHost? = slot.host) {
        slot.host = host ?: return
        // The page that is still loading lies below the draft.
        listOfNotNull(slot.next, slot.web).forEachIndexed { i, w ->
            if (w.view.parent !== host) { (w.view.parent as? ViewGroup)?.removeView(w.view); host.addView(w.view, minOf(i, host.childCount), FrameLayout.LayoutParams(-1, -1)) }
        }
        rouse(slot)
    }

    internal fun detach(slot: PageSlot, host: PageHost) { host.removeAllViews(); if (slot.host === host) { slot.host = null; rouse(slot) } }

    private fun rouse(slot: PageSlot) { val on = resumed && slot.onScreen && slot.host != null; slot.web?.awake(on); slot.next?.awake(on) }

    private fun heightKey(key: String) = "$key|${context.resources.configuration.screenWidthDp}|${context.resources.configuration.fontScale}"

    /** The screen is gone. */
    fun close() {
        if (closed) return
        closed = true; memory.flush()
        slots.values.forEach { drop(it); it.host = null }
        slots.clear(); pictures.evictAll()
    }

    companion object { const val SETTLE_MS = 600L; const val DRAFT_MS = 100L }
}

private val Json0 = kotlinx.serialization.json.Json

/** Holds the web view in the chat. It sees every touch first: taps give the page one wish, and only a sideways drag on a slider is kept from the chat. */
class PageHost(context: Context) : FrameLayout(context) {
    internal var slot: PageSlot? = null
    internal var pool: SealedPool? = null
    /** The chat may not take this gesture any more. */
    internal var mine = false; private set

    init { descendantFocusability = FOCUS_BLOCK_DESCENDANTS; clipChildren = true }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val s = slot ?: return super.dispatchTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { mine = false; s.tap.down(e.x, e.y); s.drag.down(); descendantFocusability = FOCUS_AFTER_DESCENDANTS; pool?.touched(s) }
            MotionEvent.ACTION_MOVE -> s.tap.move(e.x, e.y)
            MotionEvent.ACTION_UP -> s.tap.up()
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> s.tap.cancel()
        }
        return super.dispatchTouchEvent(e)
    }

    /** Called ahead of the chat's own look at the drag. */
    internal fun dragged(dx: Float, dy: Float) {
        if (slot?.drag?.move(dx, dy) == true) { mine = true; parent?.requestDisallowInterceptTouchEvent(true) }
    }

    /** The web view asks for whole gestures for reasons of its own. It does not get them. */
    override fun requestDisallowInterceptTouchEvent(disallow: Boolean) { if (!disallow || mine || slot?.full == true) super.requestDisallowInterceptTouchEvent(disallow) }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // A button is pressed when Enter goes down and when Space comes up.
        if (e.repeatCount == 0 && (if (e.action == KeyEvent.ACTION_DOWN) e.keyCode in DOWN else e.keyCode == KeyEvent.KEYCODE_SPACE)) slot?.tap?.key()
        return super.dispatchKeyEvent(e)
    }

    /** A page that moves its own focus around does not scroll the chat. */
    override fun requestChildRectangleOnScreen(child: android.view.View, r: android.graphics.Rect, immediate: Boolean) = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (!isInTouchMode || am?.isTouchExplorationEnabled == true) descendantFocusability = FOCUS_AFTER_DESCENDANTS
    }

    private companion object { val DOWN = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER) }
}

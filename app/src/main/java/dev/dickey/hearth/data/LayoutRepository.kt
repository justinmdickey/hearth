package dev.dickey.hearth.data

import dev.dickey.hearth.feature.home.HomeLayout
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * The layout of Home for the profile on screen. [available] false = the server has none: the app looks as it always did.
 * [layout] is the last one that could be drawn; [broken] = the server's newest cannot, [blocked] = this one stopped the app
 * once, [resetting] = the person went back to the standard one, whether the server knows it yet or not.
 */
data class LayoutState(
    val available: Boolean = false, val profile: String? = null, val rev: Long = 0L, val layout: HomeLayout? = null,
    val broken: Boolean = false, val blocked: Boolean = false, val resetting: Boolean = false,
    val ownTheme: Boolean = false, val ownAccent: Boolean = false,
) {
    /** What may be used while [active] is the profile on screen. Null = the server has not said yet. */
    fun of(active: String?): LayoutState = if (active == null || profile == null || active == profile) this else LayoutState()

    /** The layout in use. Null = the standard one. */
    val shown: HomeLayout? get() = layout.takeIf { available && !resetting && !blocked }
    /** The line that says a layout could not be shown, with the way back beside it. */
    val notice: Boolean get() = available && !resetting && (broken || blocked)
    /** There is something to go back from. */
    val custom: Boolean get() = available && !resetting && rev != 0L

    /** The person's own choice, unless the layout sets one and they have not chosen since. */
    fun theme(own: ThemeChoice): ThemeChoice = shown?.theme?.takeIf { !ownTheme } ?: own
    fun accent(own: AccentChoice): AccentChoice = shown?.accent?.takeIf { !ownAccent } ?: own
}

/** What this phone keeps of one profile's layout, so Home is right without a connection. */
internal data class KeptLayout(
    val on: Boolean = false, val rev: Long = 0L, val doc: JsonObject? = null, val broken: Boolean = false, val reset: Boolean = false,
    val ownTheme: Boolean = false, val ownAccent: Boolean = false, val blocked: List<Long> = emptyList(),
) {
    fun json(): JsonObject = buildJsonObject {
        put("on", on); put("rev", rev); doc?.let { put("doc", it) }; put("broken", broken); put("reset", reset); put("ownTheme", ownTheme); put("ownAccent", ownAccent)
        put("blocked", buildJsonArray { blocked.forEach { add(JsonPrimitive(it)) } })
    }
    companion object {
        fun of(o: JsonObject?): KeptLayout = if (o == null) KeptLayout() else KeptLayout(
            o.bool("on") == true, o.long("rev") ?: 0L, o.obj("doc"), o.bool("broken") == true, o.bool("reset") == true, o.bool("ownTheme") == true, o.bool("ownAccent") == true,
            o.arr("blocked").orEmpty().mapNotNull { (it as? JsonPrimitive)?.longOrNull },
        )
    }
}

/** One file per server and profile, the profile that was on screen last, and the layout being drawn right now. */
class LayoutStore(private val dir: File) {
    private fun name(server: String, profile: String) = "layout-" + MessageDigest.getInstance("SHA-256").digest("$server\n$profile".toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    private fun write(name: String, text: String) { try { dir.mkdirs(); val tmp = File(dir, "$name.tmp"); tmp.writeText(text); tmp.renameTo(File(dir, name)) } catch (_: Exception) {} }
    private fun read(name: String): String? = try { File(dir, name).takeIf { it.exists() }?.readText() } catch (_: Exception) { null }

    internal fun load(server: String, profile: String): KeptLayout = KeptLayout.of(read(name(server, profile) + ".json")?.let(::parseObject))
    internal fun save(server: String, profile: String, k: KeptLayout) = write(name(server, profile) + ".json", k.json().toString())
    fun last(): String? = read("last-profile")?.trim()?.takeIf { it.isNotEmpty() }
    fun setLast(profile: String) = write("last-profile", profile)

    /** Written before a layout is drawn for the first time and taken away when it has been: what is still here at a start stopped the app. */
    fun begin(server: String, profile: String, rev: Long) = write("drawing", name(server, profile) + " " + rev)
    fun end() { runCatching { File(dir, "drawing").delete() } }
    /** The layout that stopped the app last time is not drawn again. */
    @Synchronized fun blockCrashed() {
        val left = read("drawing") ?: return
        val at = left.substringBefore(' '); val rev = left.substringAfter(' ', "").trim().toLongOrNull()
        if (rev != null && Regex("layout-[0-9a-f]{32}").matches(at)) {
            val k = KeptLayout.of(read("$at.json")?.let(::parseObject))
            write("$at.json", k.copy(blocked = (k.blocked - rev + rev).takeLast(20)).json().toString())
        }
        end()
    }
}

/**
 * Reads and keeps the layout of Home (PROTOCOL.md "Home layout"). Only the assistant writes one; the person can go back: to the
 * standard one at any time, connected or not, or to the one before.
 */
class LayoutRepository(
    private val api: ProjectsApi,
    /** True when the server has layouts. Asked once per connection. Throws when it cannot be asked. */
    private val hasLayout: suspend () -> Boolean,
    private val profile: () -> String?,
    private val server: () -> String?,
    private val store: LayoutStore,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
) {
    companion object {
        const val OFFLINE = "Couldn\u2019t reach the server"
        const val GONE = "That layout is no longer kept"
        const val FAILED = "Couldn\u2019t change it back"
    }

    private val _state = MutableStateFlow(LayoutState())
    val state: StateFlow<LayoutState> = _state.asStateFlow()

    /** One call at a time. */
    private val calls = Mutex()
    @Volatile private var known: Boolean? = null

    // Guarded by [this].
    private var at: Pair<String, String>? = null
    private var kept = KeptLayout()
    private var checked = false
    private var drawnFrom: JsonObject? = null
    private var layout: HomeLayout? = null
    /** Counts what changed by itself (an event, the person): an answer asked for before that is old. */
    private var turns = 0
    /** Drawn in this run of the app without stopping it. */
    private val sound = HashSet<Any>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connected.collect { known = null; scope.launch { refresh() } } }
        // Listening before this returns, or a change that comes right now is missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { frames.collect { if (it.type == "layout.changed") onEvent(it.raw) } }
    }

    private fun onEvent(raw: JsonObject) {
        val p = profile() ?: return
        if (raw.str("profile") != p) return
        val rev = raw.long("rev") ?: return
        val on = synchronized(this) { turns++; if (known == true && at?.second == p) { accept(rev, raw.obj("layout")); true } else false }
        if (!on) scope.launch { refresh() }
    }

    /** This phone's copy, before the socket is up. */
    fun restore() { val p = profile() ?: store.last() ?: return; synchronized(this) { if (at == null) goTo(p) } }

    /** The profile changed: only what belongs to the new one shows from now on. */
    fun turn() { val p = profile() ?: return; synchronized(this) { goTo(p) } }

    private fun goTo(p: String) {
        val here = (server() ?: return) to p
        if (at == here) return
        if (!checked) { checked = true; store.blockCrashed() }
        at = here; turns++
        kept = store.load(here.first, p)
        show()
    }

    private fun change(k: KeptLayout) { val (s, p) = at ?: return; if (k != kept) { kept = k; store.save(s, p, k) }; show() }

    private fun show() {
        val k = kept
        // Read once for each document: the drawing knows by it whether this is another one.
        if (k.doc != drawnFrom) { drawnFrom = k.doc; layout = LayoutLogic.read(k.doc) }
        _state.value = LayoutState(k.on, at?.second, k.rev, layout, k.broken, k.rev in k.blocked, k.reset, k.ownTheme, k.ownAccent)
    }

    /** What the server has now. One that cannot be drawn leaves the last good one in place. */
    private fun accept(rev: Long, doc: JsonObject?) {
        val k = kept
        val good = doc != null && LayoutLogic.read(doc) != null
        val same = rev == k.rev && doc != null
        change(k.copy(
            on = true, rev = if (doc == null) 0L else rev, doc = if (doc == null || good) doc else k.doc, broken = doc != null && !good,
            reset = k.reset && same, ownTheme = k.ownTheme && same, ownAccent = k.ownAccent && same,
        ))
    }

    suspend fun refresh(): Boolean = calls.withLock {
        try { read(); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            // Switched off since it was asked: as if it had never been there.
            if (e is ProjectsException && e.status == 404 && (e.oldServer || e.body?.str("what") == "feature")) { known = false; off(); true } else false
        }
    }

    private fun off() = synchronized(this) { if (kept.on) change(kept.copy(on = false)) }

    private suspend fun read() {
        val p = profile() ?: return
        synchronized(this) { goTo(p) }
        if (!(known ?: hasLayout().also { known = it })) { off(); return }
        store.setLast(p)
        repeat(3) {
            val before = synchronized(this) { turns }
            val now = api.layout(p)
            if (profile() != p) return
            val rev = now.long("rev") ?: return
            // The person went back to the standard one and the server did not hear it yet. A layout made since then stays.
            val send = synchronized(this) { turns == before && kept.reset && rev == kept.rev && now.obj("layout") != null }
            val answer = if (send) api.resetLayout(p) else now
            if (profile() != p) return
            val taken = synchronized(this) { (turns == before).also { if (it) accept(answer.long("rev") ?: 0L, answer.obj("layout")) } }
            if (taken) return
        }
    }

    /**
     * Back to the standard Home, now; the server is told when it can be. [done] gets the layout that was left, for Undo.
     * Null when there is nothing to go back from.
     */
    fun reset(): Long? {
        val was = synchronized(this) { if (!_state.value.custom) return null; turns++; change(kept.copy(reset = true)); kept.rev }
        scope.launch { refresh() }
        return was
    }

    /** The layout [rev] again (0 = the standard one). [failed] gets the line to say when it could not be. */
    fun back(rev: Long, done: () -> Unit = {}, failed: (String) -> Unit): Job {
        // Not told to the server yet: taking it back is all there is to do, and works without a connection.
        val unsent = synchronized(this) { (kept.reset && kept.rev == rev).also { if (it) { turns++; change(kept.copy(reset = false)) } } }
        return scope.launch {
            val p = profile() ?: return@launch
            calls.withLock {
                try {
                    val before = synchronized(this@LayoutRepository) { turns }
                    // The reset may have been on its way when it was taken back.
                    if (unsent && api.layout(p).long("rev") == rev) { done(); return@withLock }
                    val answer = api.restoreLayout(p, rev)
                    if (profile() == p) synchronized(this@LayoutRepository) { if (turns == before) accept(answer.long("rev") ?: rev, answer.obj("layout")) }
                    done()
                } catch (e: ProjectsException) {
                    if (!(unsent && e.offline)) failed(if (e.offline) OFFLINE else if (e.status == 409) GONE else FAILED)
                }
            }
        }
    }

    /** The person chose a theme or an accent themselves: it stays until there is another layout. */
    fun chose(theme: Boolean = false, accent: Boolean = false) = synchronized(this) {
        val l = _state.value.shown ?: return@synchronized
        val k = kept.copy(ownTheme = kept.ownTheme || theme && l.theme != null, ownAccent = kept.ownAccent || accent && l.accent != null)
        if (k != kept) change(k)
    }

    /** The layout on screen is about to be drawn for the first time in this run. The file is there before the drawing starts. */
    fun drawing(s: LayoutState) = synchronized(this) { val (server, p) = at ?: return@synchronized; if (s.profile == p && key(s) !in sound) store.begin(server, p, s.rev) }
    fun drawn(s: LayoutState) = synchronized(this) { if (sound.size > 50) sound.clear(); if (sound.add(key(s))) store.end() }
    private fun key(s: LayoutState): Any = Triple(s.profile, s.rev, s.layout)
}

package dev.dickey.hearth.data

import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.ConnectorChange
import dev.dickey.hearth.model.ConnectorList
import dev.dickey.hearth.model.ConnectorParse
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * The connectors of one profile as the screens draw them. [live] = the list came from the server and the last call reached it:
 * only then can anything be changed. [problem] = why the last thing did not work, in a sentence.
 */
data class ConnectorsState(
    val list: ConnectorList? = null, val live: Boolean = false, val loading: Boolean = false, val offline: Boolean = false, val problem: String? = null,
    /** Switches on their way, with where they are going. */
    val moving: Map<String, Boolean> = emptyMap(),
    /** Connectors opened on their own page, with their tools. */
    val details: Map<String, AccountConnector> = emptyMap(),
    /** Connectors with a sign-in, a check or an "Always allow" on its way. */
    val busy: Set<String> = emptySet(),
    /** The profile's default on its way, with where it is going. */
    val newMoving: Boolean? = null,
    /** The profile's main switch on its way, with where it is going. */
    val useMoving: Boolean? = null,
) {
    /** The profile uses connectors at all. */
    val used: Boolean get() = useMoving ?: (list?.available == true)
    val newOn: Boolean? get() = newMoving ?: list?.newOn

    fun isOn(c: AccountConnector): Boolean = moving[c.id] ?: c.on
    /** The connector for its own page: the list's word on how it is, with the tools when they are known. */
    fun one(id: String): AccountConnector? = details[id] ?: list?.connectors?.firstOrNull { it.id == id }
}

/** The last list of each profile on this phone, so the page opens without a connection. One file per server and profile. */
class ConnectorsCache(private val dir: File) {
    private fun file(server: String, profile: String) = File(dir, "connectors-" + java.security.MessageDigest.getInstance("SHA-256").digest("$server\n$profile".toByteArray()).joinToString("") { "%02x".format(it) }.take(32) + ".json")
    fun load(server: String, profile: String): Pair<ConnectorList, Map<String, AccountConnector>>? = try {
        file(server, profile).takeIf { it.exists() }?.let { parseObject(it.readText()) }?.let { o ->
            o.obj("list")?.let(ConnectorParse::list)?.let { l -> l to o.arr("details")?.mapNotNull { ConnectorParse.connector(it as? JsonObject) }.orEmpty().associateBy { it.id } }
        }
    } catch (_: Exception) { null }
    @Synchronized fun save(server: String, profile: String, list: ConnectorList, details: Collection<AccountConnector>) {
        try {
            dir.mkdirs(); val f = file(server, profile); val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(buildJsonObject { put("list", ConnectorParse.write(list)); put("details", JsonArray(details.map(ConnectorParse::write))) }.toString()); tmp.renameTo(f)
        } catch (_: Exception) {}
    }
}

/**
 * The connectors of the Claude account per profile (PROTOCOL.md "Connectors"). The server owns every switch and every
 * "Always allow"; the phone shows them and asks. A switch moves at once and goes back when the server refuses.
 */
class ConnectorsStore(private val api: ProjectsApi, private val cache: ConnectorsCache? = null, private val server: suspend () -> String? = { null }) {
    private val _state = MutableStateFlow<Map<String, ConnectorsState>>(emptyMap())
    val state: StateFlow<Map<String, ConnectorsState>> = _state.asStateFlow()
    private fun of(profile: String) = _state.value[profile] ?: ConnectorsState()
    private fun edit(profile: String, f: (ConnectorsState) -> ConnectorsState) = _state.update { it + (profile to f(it[profile] ?: ConnectorsState())) }

    /** Counts loads and changes, so an answer that was on its way before a change never puts the old state back. */
    private val clock = AtomicLong()
    private val changed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val shown = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun touch(profile: String, id: String) { changed["$profile\n$id"] = clock.incrementAndGet() }

    suspend fun load(profile: String, refresh: Boolean = false) {
        if (of(profile).list == null) saved(profile)
        val began = clock.incrementAndGet()
        edit(profile) { it.copy(loading = true) }
        try {
            val l = api.connectors(profile, refresh)
            if (began < (shown[profile] ?: 0L)) return
            shown[profile] = began
            show(profile, l, began)
        } catch (e: Exception) { failed(profile, "Couldn\u2019t load the connectors", e) }
        finally { edit(profile) { it.copy(loading = false) } }
    }

    /** Put [l], asked for at [began], on the page: a row that was switched since then keeps what the switch said. */
    private suspend fun show(profile: String, l: ConnectorList, began: Long) {
        edit(profile) { st ->
            fun late(id: String) = (changed["$profile\n$id"] ?: 0L) > began || id in st.moving
            val held = st.list?.connectors.orEmpty().associateBy(ConnectorLogic::key)
            val rows = l.connectors.map { c -> held[ConnectorLogic.key(c)]?.takeIf { late(c.id) } ?: c }
            // The page of one connector follows the list; its tools are read when it is opened.
            val details = st.details.mapNotNull { (id, d) -> rows.firstOrNull { it.id == id && it.name == d.name }?.let { id to it.copy(tools = d.tools) } }.toMap()
            st.copy(list = l.copy(connectors = rows), live = true, offline = false, problem = null, details = details)
        }
        keep(profile)
    }

    /** The profile's default for connectors nobody switched by hand. The answer is the whole list. True when it is on from the next message. */
    suspend fun setNew(profile: String, on: Boolean): Boolean {
        val st = of(profile)
        if (!st.live || st.newMoving != null) return false
        val began = clock.incrementAndGet()
        edit(profile) { it.copy(newMoving = on, problem = null) }
        return try {
            val l = api.setNewConnectors(profile, on)
            shown[profile] = clock.incrementAndGet()          // a list asked for before this answer may still have the old default
            show(profile, l, began); on
        } catch (e: Exception) { failed(profile, "Couldn\u2019t change the switch", e); false }
        finally { edit(profile) { it.copy(newMoving = null) } }
    }

    /** One connector with its tools. */
    suspend fun open(profile: String, id: String) {
        if (of(profile).list == null) saved(profile)
        val began = clock.incrementAndGet()
        edit(profile) { it.copy(loading = true) }
        try {
            val c = api.connector(profile, id)
            // First that the server answers, then what it said: a button that shows can be pressed.
            edit(profile) { it.copy(live = true, offline = false, problem = null) }
            if ((changed["$profile\n$id"] ?: 0L) < began && id !in of(profile).moving) apply(profile, c)
        } catch (e: Exception) { failed(profile, "Couldn\u2019t load this connector", e) }
        finally { edit(profile) { it.copy(loading = false) } }
    }

    /** Move one switch. True = it counts from the next message, false = at once, null = nothing changed ([ConnectorsState.problem] says why). */
    suspend fun set(profile: String, id: String, on: Boolean): Boolean? = move(profile, id, on) { api.setConnector(profile, id, on) }

    /** Give one connector back to the profile's default. The answer is as for [set]. */
    suspend fun follow(profile: String, id: String): Boolean? {
        val st = of(profile)
        return move(profile, id, st.newOn ?: (st.one(id)?.on == true)) { api.followDefault(profile, id) }
    }

    private suspend fun move(profile: String, id: String, on: Boolean, send: suspend () -> ConnectorChange): Boolean? {
        val st = of(profile)
        if (!st.live || id in st.moving) return null
        edit(profile) { it.copy(moving = it.moving + (id to on), problem = null) }
        return try {
            val r = send()
            touch(profile, id)
            apply(profile, r.connector)
            r.connector.on && r.nextMessage && !r.connector.blocked   // a blocked one does not work from the next message either
        } catch (e: Exception) { failed(profile, "Couldn\u2019t change the switch", e); null }
        finally { edit(profile) { it.copy(moving = it.moving - id) } }
    }

    /** The address to sign in at, already checked, or null: then [ConnectorsState.problem] says why nothing opens. */
    suspend fun signIn(profile: String, id: String): String? = step(profile, id, "Couldn\u2019t start the sign-in") {
        ConnectorLogic.signInUrl(api.connectorSignIn(profile, id)) ?: run { edit(profile) { it.copy(problem = ConnectorLogic.NOT_OPENED) }; null }
    }

    /** Ask the connector again. Returns what came of it, in the server's sentence. */
    suspend fun check(profile: String, id: String): String? = step(profile, id, "Couldn\u2019t check it") {
        val (c, said) = api.checkConnector(profile, id)
        touch(profile, id); apply(profile, c)
        said?.takeIf { it.isNotBlank() } ?: (ConnectorLogic.name(c.name) + ": " + ConnectorLogic.state(c, c.on).first)
    }

    /** Let one tool run without a question, or ask again. True when the server took it. */
    suspend fun always(profile: String, id: String, tool: String, allow: Boolean): Boolean = step(profile, id, "Couldn\u2019t change that") {
        val c = api.setAlways(profile, id, tool, allow)
        touch(profile, id); apply(profile, c); true
    } == true

    /** Let this profile use the account's connectors, or not at all. The server keeps the switch of each one meanwhile. */
    suspend fun use(profile: String, on: Boolean) {
        val st = of(profile)
        if (!st.live || st.useMoving != null) return
        edit(profile) { it.copy(useMoving = on, loading = true, problem = null) }
        try {
            api.useConnectors(profile, on)
            shown[profile] = clock.incrementAndGet()          // a list asked for before this answer may still say the opposite
            if (!on) { edit(profile) { it.copy(list = ConnectorList(false, "account_connectors_off", newOn = it.list?.newOn)) }; keep(profile) }
        } catch (e: Exception) { edit(profile) { it.copy(useMoving = null, loading = false) }; failed(profile, if (on) "Couldn\u2019t turn them on" else "Couldn\u2019t change the switch", e); return }
        try { load(profile) } finally { edit(profile) { it.copy(useMoving = null) } }
    }

    private suspend fun <T> step(profile: String, id: String, what: String, f: suspend () -> T?): T? {
        val st = of(profile)
        if (!st.live || id in st.busy) return null
        edit(profile) { it.copy(busy = it.busy + id, problem = null) }
        return try { f() } catch (e: Exception) { failed(profile, what, e); null } finally { edit(profile) { it.copy(busy = it.busy - id) } }
    }

    private suspend fun apply(profile: String, c: AccountConnector) {
        edit(profile) { st ->
            val rows = st.list?.connectors.orEmpty().map { r ->
                when {
                    r.id != c.id -> r
                    r.name == c.name -> c.copy(tools = null)
                    // Two that share an id share the switch.
                    else -> r.copy(on = c.on, followsDefault = c.followsDefault, state = if (!c.on) ConnectorState.Off else if (r.state == ConnectorState.Off) c.state else r.state)
                }
            }
            st.copy(list = st.list?.copy(connectors = rows), details = st.details + (c.id to c.copy(tools = c.tools ?: st.details[c.id]?.tools)))
        }
        keep(profile)
    }

    private fun failed(profile: String, what: String, e: Exception) {
        if (e is CancellationException) throw e
        val ex = e as? ProjectsException
        val off = ex == null || ex.offline
        edit(profile) { it.copy(problem = ConnectorLogic.failed(what, off, ex?.message), offline = off, live = it.live && !off) }
    }

    private suspend fun saved(profile: String) {
        val at = server() ?: return
        val (l, d) = withContext(Dispatchers.IO) { cache?.load(at, profile) } ?: return
        edit(profile) { if (it.list == null) it.copy(list = l, details = d) else it }
    }

    private suspend fun keep(profile: String) {
        val at = server() ?: return
        val st = of(profile); val l = st.list ?: return
        withContext(Dispatchers.IO) { cache?.save(at, profile, l, st.details.values) }
    }
}

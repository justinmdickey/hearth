package dev.dickey.hearth.data

import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.model.AccountConnector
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
) {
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

    suspend fun load(profile: String, refresh: Boolean = false) { val l = api.connectors(profile, refresh); edit(profile) { it.copy(list = l, live = true) } }
    suspend fun open(profile: String, id: String) { val c = api.connector(profile, id); edit(profile) { it.copy(details = it.details + (id to c)) } }
    suspend fun set(profile: String, id: String, on: Boolean): Boolean? = api.setConnector(profile, id, on).nextMessage
    suspend fun signIn(profile: String, id: String): String? = api.connectorSignIn(profile, id)
    suspend fun check(profile: String, id: String): String? = api.checkConnector(profile, id).second
    suspend fun always(profile: String, id: String, tool: String, allow: Boolean): Boolean { api.setAlways(profile, id, tool, allow); return true }
    suspend fun allow(profile: String) { api.allowConnectors(profile) }
}

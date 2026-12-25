package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How a connector of the Claude account is. A word this app does not know is [Unknown]: never drawn as ready. */
enum class ConnectorState(val wire: String) {
    Ready("ready"), NeedsSignIn("needs_sign_in"), Connecting("connecting"), NotAnswering("not_answering"), Blocked("blocked"), Off("off"), Unknown("");
    companion object { fun of(s: String?) = entries.firstOrNull { it.wire == s && it != Unknown } ?: Unknown }
}

/** One tool of a connector. [asks] = a question comes before each use. A mark the server leaves out counts as the careful one. */
data class ConnectorTool(
    val name: String, val readOnly: Boolean = false, val destructive: Boolean = false, val asks: Boolean = true,
    val always: Boolean = false, val canAlways: Boolean = false,
)

/** A connector of the Claude account in one profile. [tools] is null in the list, and filled on its own page. */
data class AccountConnector(
    val id: String, val name: String, val state: ConnectorState, val on: Boolean, val message: String? = null,
    val toolCount: Int = 0, val canSignIn: Boolean = false, val tools: List<ConnectorTool>? = null,
    /** False = the person switched it in this profile. Null = the server did not say. */
    val followsDefault: Boolean? = null,
    /** The organization doesn't allow it, also said while it is off here. */
    val blocked: Boolean = false,
)

/** The connectors of one profile. [available] false = there are none to show, and [message] is the server's reason. */
data class ConnectorList(
    val available: Boolean, val reason: String? = null, val message: String? = null, val checkedAt: Long? = null, val checking: Boolean = false,
    val connectors: List<AccountConnector> = emptyList(),
    /** The profile's default: what a connector nobody switched by hand here is. Null = the server did not say. */
    val newOn: Boolean? = null,
)

/** What a switch did. [nextMessage] = it counts from the next message, not in a run that is going on. */
data class ConnectorChange(val connector: AccountConnector, val nextMessage: Boolean)

/** Which connector and tool an approval is about. Any part can be empty when the server's answer was not whole. */
data class ConnectorAsk(val id: String, val name: String, val tool: String, val canAlways: Boolean = false, val destructive: Boolean = false) {
    val whole get() = id.isNotBlank() && name.isNotBlank() && tool.isNotBlank()
}

object ConnectorParse {
    fun connector(o: JsonObject?): AccountConnector? {
        val id = o?.str("id")?.takeIf { it.isNotBlank() } ?: return null
        return AccountConnector(
            id, o.str("name")?.takeIf { it.isNotBlank() } ?: id, ConnectorState.of(o.str("state")), o.bool("on") == true, o.str("message")?.takeIf { it.isNotBlank() },
            (o.long("toolCount") ?: 0L).coerceIn(0L, 100_000L).toInt(), o.bool("canSignIn") == true,
            o.arr("tools")?.mapNotNull { tool(it as? JsonObject) }, o.bool("followsDefault"), o.bool("blocked") == true,
        )
    }

    private fun tool(o: JsonObject?): ConnectorTool? {
        val name = o?.str("name")?.takeIf { it.isNotBlank() } ?: return null
        val always = o.bool("alwaysAllowed") == true
        val destructive = o.bool("destructive") == true
        return ConnectorTool(name, o.bool("readOnly") == true, destructive, o.bool("asks") ?: true, always, o.bool("canAlwaysAllow") == true && !destructive)
    }

    fun list(o: JsonObject): ConnectorList = ConnectorList(
        o.bool("available") == true, o.str("reason"), o.str("message")?.takeIf { it.isNotBlank() }, o.long("checkedAt"), o.bool("checking") == true,
        o.arr("connectors")?.mapNotNull { connector(it as? JsonObject) }.orEmpty(),
        when (o.str("newConnectors")) { "on" -> true; "off" -> false; else -> null },
    )

    /** The connector an approval is about: from its `connector` object, or from a `risk` that says so. Null = not a connector's. */
    fun ask(o: JsonObject): ConnectorAsk? {
        val c = o.obj("connector")
        val risk = o.str("risk").orEmpty()
        if (c == null && !risk.startsWith("connector")) return null
        val destructive = risk == "connector_destructive"
        return ConnectorAsk(c?.str("id").orEmpty(), c?.str("name").orEmpty(), c?.str("tool").orEmpty(), c?.bool("canAlwaysAllow") == true && !destructive, destructive)
    }

    // ---- the copy on this phone, in the server's own words so that [list] and [connector] read it back
    fun write(l: ConnectorList): JsonObject = buildJsonObject {
        put("available", l.available); put("reason", text(l.reason)); put("message", text(l.message)); put("checkedAt", l.checkedAt?.let(::JsonPrimitive) ?: JsonNull)
        put("newConnectors", text(l.newOn?.let { if (it) "on" else "off" }))
        put("connectors", JsonArray(l.connectors.map(::write)))
    }
    fun write(c: AccountConnector): JsonObject = buildJsonObject {
        put("id", c.id); put("name", c.name); put("state", c.state.wire); put("on", c.on); put("message", text(c.message)); put("toolCount", c.toolCount); put("canSignIn", c.canSignIn)
        c.followsDefault?.let { put("followsDefault", it) }; put("blocked", c.blocked)
        c.tools?.let { ts -> put("tools", JsonArray(ts.map { t -> buildJsonObject { put("name", t.name); put("readOnly", t.readOnly); put("destructive", t.destructive); put("asks", t.asks); put("alwaysAllowed", t.always); put("canAlwaysAllow", t.canAlways) } })) }
    }
    private fun text(s: String?) = s?.let(::JsonPrimitive) ?: JsonNull
}

package dev.dickey.hearth.net

import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** What a device card shows and can do, exactly as the server's device API says (the app knows nothing about Home Assistant domains). */
data class DeviceState(
    val entityId: String, val domain: String, val name: String, val state: String, val display: String, val available: Boolean,
    val readonly: Boolean, val readonlyReason: String?, val updated: String?, val controls: List<DeviceControl>, val details: List<Pair<String, String>>,
)

sealed interface DeviceControl {
    data class Toggle(val on: Boolean) : DeviceControl
    /** A slider (released = one action) or a stepper (plus and minus). Sends `{action, data:{field:value}}`. */
    data class Level(val stepper: Boolean, val key: String, val label: String, val min: Double, val max: Double, val step: Double, val unit: String, val value: Double, val action: String, val field: String) : DeviceControl
    data class Buttons(val buttons: List<Pair<String, String>>) : DeviceControl
    data class Button(val label: String, val action: String) : DeviceControl
}

/** [code] is the server's error code (forbidden, not_found, ha_unavailable, rate_limited, conflict, bad_request) or "offline". The message is safe to show. */
class DeviceException(val code: String, message: String) : Exception(message)

open class DevicesApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    open suspend fun get(entity: String): DeviceState = call("GET", entity, null)
    open suspend fun act(entity: String, action: String, data: Map<String, Double> = emptyMap(), session: String? = null): DeviceState {
        val body = buildJsonObject {
            put("action", action)
            if (data.isNotEmpty()) put("data", buildJsonObject { data.forEach { (k, v) -> put(k, if (v == Math.rint(v) && Math.abs(v) < 1e9) JsonPrimitive(v.toLong()) else JsonPrimitive(v)) } })
            session?.let { put("session", it) }
        }
        return call("POST", "$entity/action", body.toString())
    }

    private suspend fun call(method: String, rest: String, body: String?): DeviceState = withContext(Dispatchers.IO) {
        val cfg = server() ?: throw DeviceException("offline", "Not connected")
        val url = cfg.address.trimEnd('/').toHttpUrl().newBuilder().addPathSegment("api").addPathSegment("devices").apply { rest.split('/').forEach { addPathSegment(it) } }.build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").method(method, body?.toRequestBody("application/json".toMediaType())).build()
        try {
            http.newCall(req).execute().use { r ->
                val text = r.body.string()
                val o = parseObject(text)
                if (!r.isSuccessful) throw DeviceException(o?.str("error") ?: "http_${r.code}", o?.str("message") ?: "The server said no (${r.code})")
                parseState(if (method == "POST") o?.obj("state") else o) ?: throw DeviceException("bad_response", "The server's answer was not readable")
            }
        } catch (e: DeviceException) { throw e } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { throw DeviceException("offline", "Can't reach the server") }
    }

    companion object {
        private fun JsonElement?.num() = (this as? JsonPrimitive)?.doubleOrNull
        fun parseState(o: JsonObject?): DeviceState? {
            o ?: return null
            val id = o.str("entity_id") ?: return null
            val controls = o.arr("controls")?.mapNotNull { (it as? JsonObject)?.let(::control) } ?: emptyList()
            val details = o.arr("details")?.mapNotNull { d -> (d as? JsonObject)?.let { (it.str("label") ?: return@let null) to (it.str("value") ?: "") } } ?: emptyList()
            val reason = o.str("readonly_reason")
            val available = o.bool("available") != false
            return DeviceState(id, o.str("domain").orEmpty(), o.str("name") ?: id, o.str("state").orEmpty(), o.str("display").orEmpty(), available,
                o.bool("readonly") == true || reason != null, reason, o.str("updated"), if (available) controls else emptyList(), details)
        }
        private fun control(c: JsonObject): DeviceControl? = when (c.str("type")) {
            "toggle" -> DeviceControl.Toggle(c.bool("on") == true)
            "slider", "stepper" -> DeviceControl.Level(c.str("type") == "stepper", c.str("key").orEmpty(), c.str("label").orEmpty(), c["min"].num() ?: 0.0, c["max"].num() ?: 100.0, c["step"].num() ?: 1.0,
                c.str("unit").orEmpty(), c["value"].num() ?: 0.0, c.str("action") ?: return null, c.str("field") ?: return null)
            "buttons" -> DeviceControl.Buttons(c.arr("buttons")?.mapNotNull { b -> (b as? JsonObject)?.let { (it.str("label") ?: return@let null) to (it.str("action") ?: return@let null) } } ?: emptyList())
            "button" -> DeviceControl.Button(c.str("label").orEmpty(), c.str("action") ?: return null)
            else -> null
        }
    }
}

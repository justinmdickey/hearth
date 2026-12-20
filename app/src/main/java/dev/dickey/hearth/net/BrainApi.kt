package dev.dickey.hearth.net

import dev.dickey.hearth.model.HaStatus
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** A brain call failed. [message] is one short line that is fine to show. */
class BrainException(message: String, val status: Int = 0) : Exception(message)

/**
 * The server's /api/brain (docs/backend/BRAIN-API.md). Same address and bearer token as the agent socket.
 * Every method throws [BrainException] only.
 */
class BrainApi(private val http: OkHttpClient, private val profile: () -> String? = { null }, private val server: suspend () -> ServerConfig?) : dev.dickey.hearth.data.ChecksApi {
    private val json = "application/json".toMediaType()

    private suspend fun call(method: String, path: String, body: JsonObject? = null, query: Map<String, String> = emptyMap(), bodyNull: Boolean = false): JsonObject {
        val cfg = server() ?: throw BrainException("No server set")
        val url = try {
            (cfg.address.trimEnd('/') + "/api/brain" + path).toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) }; profile()?.let { addQueryParameter("profile", it) } }.build()
        } catch (_: IllegalArgumentException) { throw BrainException("Bad server address") }
        val payload = when { body != null -> body.toString(); bodyNull -> "null"; else -> null }
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}")
            .method(method, payload?.toRequestBody(json) ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody(json)).build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(req).execute().use { r ->
                    val text = r.body?.string().orEmpty()
                    val o = parseObject(text)
                    if (!r.isSuccessful) throw BrainException(o?.str("message") ?: errorLine(r.code), r.code)
                    o ?: JsonObject(emptyMap())
                }
            } catch (e: IOException) { throw BrainException("Offline") }
        }
    }

    private fun errorLine(code: Int) = when (code) {
        401 -> "The token was refused"; 404 -> "Not found"; 409 -> "That change can't be undone cleanly"; 413 -> "That's too long"; 503 -> "The server can't do that right now"
        else -> "The server had a problem"
    }

    suspend fun counts(): Map<String, Int> = call("GET", "").obj("counts")?.let { c -> c.keys.associateWith { c.long(it)?.toInt() ?: 0 } } ?: emptyMap()
    suspend fun list(kind: String): List<JsonObject> = call("GET", "/$kind").arr("items")?.mapNotNull { it.asObj() } ?: emptyList()
    suspend fun create(kind: String, body: JsonObject): JsonObject = call("POST", "/$kind", body)
    suspend fun put(kind: String, id: String, body: JsonObject): JsonObject = call("PUT", "/$kind/$id", body)
    suspend fun delete(kind: String, id: String) { call("DELETE", "/$kind/$id") }
    /** Run an automation now. Answers the id of its own chat. */
    suspend fun runAutomation(id: String): String? = call("POST", "/automations/$id/run").let { it.str("chatId") ?: it.str("sessionId") }
    suspend fun log(limit: Int = 30): List<JsonObject> = call("GET", "/log", query = mapOf("limit" to limit.toString())).arr("commits")?.mapNotNull { it.asObj() } ?: emptyList()
    suspend fun revert(commit: String) { call("POST", "/revert", buildJsonObject { put("commit", commit) }) }
    /** Which conversation automations post into. */
    suspend fun setTarget(sessionId: String?) { call("PUT", "/target", if (sessionId == null) null else buildJsonObject { put("sessionId", sessionId) }, bodyNull = sessionId == null) }

    /** The five access switches, by server key. */
    suspend fun access(): Map<String, Boolean> = call("GET", "/access").let { o -> o.keys.mapNotNull { k -> o.bool(k)?.let { k to it } }.toMap() }
    suspend fun setAccess(changes: Map<String, Boolean>): Map<String, Boolean> =
        call("PUT", "/access", buildJsonObject { changes.forEach { (k, v) -> put(k, v) } }).let { o -> o.keys.mapNotNull { k -> o.bool(k)?.let { k to it } }.toMap() }

    /** Home Assistant connection. The token goes up once and is never returned. */
    suspend fun ha(): HaStatus = haOf(call("GET", "/ha"))
    suspend fun connectHa(url: String?, token: String?): HaStatus =
        haOf(call("PUT", "/ha", buildJsonObject { if (!url.isNullOrBlank()) put("url", url); if (!token.isNullOrBlank()) put("token", token) }))
    suspend fun disconnectHa(): HaStatus = haOf(call("DELETE", "/ha"))
    private fun haOf(o: JsonObject) = HaStatus(o.bool("connected") == true, o.str("url").orEmpty(), o.str("user"), o.str("error"))

    /** Saved checklist ticks of one conversation: `"<entryId>:<listIndex>" -> [ticked...]`. */
    override suspend fun checks(session: String): Map<String, List<Boolean>> =
        call("GET", "/checks", query = mapOf("session" to session)).obj("checks")?.let { c -> c.keys.associateWith { k -> c.arr(k)?.map { (it as? JsonPrimitive)?.content == "true" } ?: emptyList() } } ?: emptyMap()
    override suspend fun putCheck(session: String, entry: String, list: Int, index: Int, checked: Boolean) {
        call("PUT", "/checks", buildJsonObject { put("session", session); put("entry", entry); put("list", list); put("index", index); put("checked", checked) })
    }

    /** Approvals waiting, for any session or one. Each is `{id, summary, detail, ...}`. */
    suspend fun approvals(sessionId: String? = null): List<JsonObject> =
        call("GET", "/approvals", query = if (sessionId == null) emptyMap() else mapOf("sessionId" to sessionId)).arr("approvals")?.mapNotNull { it.asObj() } ?: emptyList()
    suspend fun answerApproval(id: String, allow: Boolean) { call("POST", "/approvals/$id", buildJsonObject { put("decision", if (allow) "allow" else "deny") }) }
}

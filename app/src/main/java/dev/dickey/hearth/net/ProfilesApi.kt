package dev.dickey.hearth.net

import dev.dickey.hearth.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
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

/** A profile call failed. [code] is the server's error code (`conflict`, `engine_unavailable`, ...) or null; [status] 0 = could not reach it, 404 on the list = an older server. */
class ProfileException(message: String, val status: Int = 0, val code: String? = null) : Exception(message) {
    val offline get() = status == 0
    val unsupported get() = status == 404 && code == null
}

/** The 1.9 REST routes: profiles, topics, timeline, engines, models, server info. Open so tests can stand in for the network. */
open class ProfilesApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    private val json = "application/json".toMediaType()

    private suspend fun call(method: String, vararg path: String, query: Map<String, String?> = emptyMap(), body: JsonObject? = null): JsonObject {
        val cfg = server() ?: throw ProfileException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw ProfileException("Bad server address") }
            .newBuilder().apply { path.forEach { addPathSegment(it) }; query.forEach { (k, v) -> if (!v.isNullOrEmpty()) addQueryParameter(k, v) } }.build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}")
            .method(method, body?.toString()?.toRequestBody(json) ?: if (method == "GET") null else "{}".toRequestBody(json)).build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(req).execute().use { r ->
                    val text = r.body.string()
                    val o = parseObject(text)
                    if (!r.isSuccessful) throw ProfileException(o?.str("message") ?: line(r.code), r.code, o?.str("error"))
                    o ?: JsonObject(emptyMap())
                }
            } catch (e: IOException) { throw ProfileException("Offline") }
        }
    }

    private fun line(code: Int) = when (code) { 401 -> "The token was refused"; 404 -> "Not found"; 409 -> "That can't be done now"; 413 -> "That's too big"; else -> "The server had a problem" }

    open suspend fun list(): ProfileList = call("GET", "api", "profiles").let { o ->
        ProfileList(o.arr("profiles")?.mapNotNull { (it as? JsonObject)?.let(Profile::of) }.orEmpty(), o.str("active"), o.str("activeTopic"))
    }
    open suspend fun get(id: String): Profile = Profile.of(call("GET", "api", "profiles", id)) ?: throw ProfileException("Unexpected answer from the server")
    open suspend fun create(name: String, template: String?): Profile = Profile.of(call("POST", "api", "profiles", body = buildJsonObject { put("name", name); if (template != null) put("template", template) }).let { it.obj("profile") ?: it }) ?: throw ProfileException("Unexpected answer from the server")
    open suspend fun patch(id: String, patch: JsonObject): Profile = Profile.of(call("PATCH", "api", "profiles", id, body = patch).let { it.obj("profile") ?: it }) ?: throw ProfileException("Unexpected answer from the server")
    open suspend fun archive(id: String) { call("DELETE", "api", "profiles", id) }
    open suspend fun setActive(id: String): JsonObject = call("PUT", "api", "profiles", "active", body = buildJsonObject { put("id", id) })
    /** `/new`: a fresh conversation in the profile, made active. Returns its session id. */
    open suspend fun newTopic(id: String, title: String? = null): String {
        val o = call("POST", "api", "profiles", id, "topics", body = buildJsonObject { if (title != null) put("title", title) })
        return o.obj("topic")?.str("sessionId") ?: throw ProfileException("Unexpected answer from the server")
    }
    open suspend fun topics(id: String): List<Topic> = call("GET", "api", "profiles", id, "topics").arr("topics")?.mapNotNull { (it as? JsonObject)?.let(ProfileParse::topic) }.orEmpty()
    open suspend fun timeline(id: String, limit: Int = 3, before: String? = null): TimelinePage = call("GET", "api", "profiles", id, "timeline", query = mapOf("limit" to limit.toString(), "before" to before)).let { o ->
        TimelinePage(o.arr("topics")?.mapNotNull { (it as? JsonObject)?.let(ProfileParse::topic) }.orEmpty(), o.str("nextBefore"))
    }
    open suspend fun engines(): List<EngineInfo> = ProfileParse.engines(call("GET", "api", "profiles", "engines").arr("engines"))
    open suspend fun models(): List<ModelInfo> = call("GET", "api", "models").arr("models")?.mapNotNull { (it as? JsonObject)?.let { o -> o.str("id")?.let { id -> ModelInfo(id, o.str("name") ?: id, o.str("provider").orEmpty(), o.long("contextWindow")) } } }.orEmpty()
    open suspend fun serverInfo(): ServerInfo = call("GET", "api", "server-info").let { o ->
        ServerInfo(o.str("version").orEmpty(), o.str("piVersion"), o.obj("profiles")?.long("count")?.toInt() ?: 0, ProfileParse.engines(o.arr("engines")), o.long("uptimeSeconds"), o.arr("errors")?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty())
    }
}

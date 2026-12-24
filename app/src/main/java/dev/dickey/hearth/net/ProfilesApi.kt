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
    /** [profile] (1.15) asks for the models valid for that profile's engine; an older server ignores it and answers every model. */
    open suspend fun models(refresh: Boolean = false, profile: String? = null, chat: String? = null, allowed: Boolean = false): List<ModelInfo> = call("GET", "api", "models", query = mapOf("refresh" to if (refresh) "1" else null, "profile" to profile, "chat" to chat, "allowed" to if (allowed) "1" else null)).arr("models")?.mapNotNull { (it as? JsonObject)?.let(::modelOf) }.orEmpty()

    /** 1.15: the slash commands for a profile (and chat). An older server answers 404. */
    open suspend fun commands(profile: String?, chat: String? = null): CommandCatalogue = ClaudeParse.catalogue(call("GET", "api", "commands", query = mapOf("profile" to profile, "chat" to chat)))

    /** 1.15: a server-built sheet, [name] is usage. [tz] is the phone's time zone id, so reset times read in local time. */
    open suspend fun panel(name: String, profile: String?, chat: String? = null, tz: String? = null): Panel =
        ClaudeParse.panel(call("GET", "api", "panels", name, query = mapOf("profile" to profile, "chat" to chat, "tz" to tz)), name.replaceFirstChar { it.uppercase() })

    private fun modelOf(o: JsonObject): ModelInfo? {
        val id = o.str("id") ?: return null
        // cost is USD per million tokens: a number, or {input, output, ...}.
        val cost = o["cost"]
        val cin = (cost as? JsonObject)?.dbl("input") ?: (cost as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
        val cout = (cost as? JsonObject)?.dbl("output") ?: cin
        return ModelInfo(id, o.str("name") ?: id, o.str("provider").orEmpty(), o.long("contextWindow"), o.arr("input")?.any { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "image" } == true, cin, cout,
            o.arr("thinkingLevels")?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty(), o.bool("reasoning") == true,
            available = o.bool("available"), reason = o.str("reason")?.let { ClaudeParse.clean(it, 160) }?.takeIf { it.isNotEmpty() },
            resolvedModel = o.str("resolvedModel")?.takeIf { it.isNotBlank() }, description = o.str("description")?.let { ClaudeParse.clean(it, 80) }?.takeIf { it.isNotEmpty() },
            versionName = o.str("versionName")?.trim()?.takeIf { VERSION_NAME.matches(it) },
            engine = o.str("engine"), usable = o.bool("usable"), reasonCode = o.str("reasonCode"), inClaudeChat = o.bool("inClaudeChat") == true)
    }
    /** "Opus 5.6", "Sonnet 4": a family word and a version, nothing else. */
    private val VERSION_NAME = Regex("^[A-Z][a-z]{2,11} \\d{1,2}(\\.\\d{1,2})?$")

    open suspend fun providers(): List<ProviderInfo> = call("GET", "api", "providers").arr("providers")?.mapNotNull { (it as? JsonObject)?.let(::providerOf) }.orEmpty()
    /** Save a key ("" removes it) and/or the enable switch. The answer carries only the hint of the key. */
    open suspend fun putProvider(id: String, apiKey: String? = null, enabled: Boolean? = null, name: String? = null, baseUrl: String? = null): ProviderInfo =
        providerOf(call("PUT", "api", "providers", id, body = buildJsonObject { apiKey?.let { put("apiKey", it) }; enabled?.let { put("enabled", it) }; name?.let { put("name", it) }; baseUrl?.let { put("baseUrl", it) } })) ?: throw ProfileException("Bad answer")
    /** A custom OpenAI-compatible provider. The key is optional. */
    open suspend fun createProvider(name: String, baseUrl: String, apiKey: String? = null): ProviderInfo =
        providerOf(call("POST", "api", "providers", body = buildJsonObject { put("name", name); put("baseUrl", baseUrl); apiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) } })) ?: throw ProfileException("Bad answer")
    /** Custom providers only (a built-in answers 409 "builtin"). */
    open suspend fun deleteProvider(id: String) { call("DELETE", "api", "providers", id) }
    /** Fetch every provider's list again now; answers the models. */
    open suspend fun refreshModels(): List<ModelInfo> = call("POST", "api", "models", "refresh").arr("models")?.mapNotNull { (it as? JsonObject)?.let(::modelOf) }.orEmpty()
    private fun providerOf(o: JsonObject): ProviderInfo? = o.str("id")?.let { id -> ProviderInfo(id, o.str("name") ?: id, o.bool("configured") == true, o.bool("enabled") != false, o.long("modelCount")?.toInt() ?: 0, o.str("status") ?: "ok", o.str("error"), o.str("keyHint"), o.str("baseUrl").orEmpty(), o.bool("builtin") != false, o.str("fetchedAt")) }

    /** Switch the live conversation's model from its next turn. */
    open suspend fun setSessionModel(sessionId: String, provider: String, modelId: String) { call("POST", "api", "sessions", sessionId, "model", body = buildJsonObject { put("provider", provider); put("modelId", modelId) }) }
    open suspend fun serverInfo(): ServerInfo = call("GET", "api", "server-info").let { o ->
        ServerInfo(o.str("version").orEmpty(), o.str("piVersion"), o.obj("profiles")?.long("count")?.toInt() ?: 0, ProfileParse.engines(o.arr("engines")), o.long("uptimeSeconds"), o.arr("errors")?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(), dev.dickey.hearth.model.ServerFeatures.of(o.obj("features"), o))
    }
}

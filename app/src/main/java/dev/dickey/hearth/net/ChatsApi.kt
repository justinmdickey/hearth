package dev.dickey.hearth.net

import dev.dickey.hearth.data.ApprovalEntry
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatPage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.SearchHit
import dev.dickey.hearth.data.SearchPage
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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

/** A chats call failed. [code] is the server's error code, [status] 0 = could not reach it, 404 with no code = a server older than 1.13. */
class ChatsException(message: String, val status: Int = 0, val code: String? = null) : Exception(message) {
    val offline get() = status == 0
    val oldServer get() = status == 404 && code == null
}

/** What the server says about a created chat: the chat, its session id and whether it is still a draft (no first message yet). */
data class CreatedChat(val chat: ChatSummary, val draft: Boolean)

/** The 1.13 REST routes (hearth-113-contract.md): the chat index, create-on-first-send, search, the approvals log. Open so tests can stand in for the network. */
open class ChatsApi(private val http: OkHttpClient, private val profile: () -> String? = { null }, private val server: suspend () -> ServerConfig?) {
    private val json = "application/json".toMediaType()

    private suspend fun call(method: String, vararg path: String, query: Map<String, String?> = emptyMap(), body: JsonObject? = null): JsonObject {
        val cfg = server() ?: throw ChatsException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw ChatsException("Bad server address") }
            .newBuilder().apply { path.forEach { addPathSegment(it) }; query.forEach { (k, v) -> if (!v.isNullOrEmpty()) addQueryParameter(k, v) } }.build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}")
            .method(method, body?.toString()?.toRequestBody(json) ?: if (method == "GET") null else "{}".toRequestBody(json)).build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(req).execute().use { r ->
                    val o = parseObject(r.body.string())
                    if (!r.isSuccessful) throw ChatsException(o?.str("message") ?: line(r.code), r.code, o?.str("error"))
                    o ?: JsonObject(emptyMap())
                }
            } catch (e: IOException) { throw ChatsException("Offline") }
        }
    }

    private fun line(code: Int) = when (code) { 400 -> "That wasn't accepted"; 401 -> "The token was refused"; 404 -> "Not found"; 409 -> "That can't be done now"; 413 -> "That's too big"; else -> "The server had a problem" }

    open suspend fun list(limit: Int = 100, before: String? = null, deleted: Boolean = false): ChatPage = call("GET", "api", "chats", query = mapOf("profile" to profile(), "limit" to limit.toString(), "before" to before, "deleted" to if (deleted) "1" else null)).let { o ->
        ChatPage(o.arr("chats")?.mapNotNull { (it as? JsonObject)?.let(ChatParse::chat) }.orEmpty(), o.str("nextBefore"), o.long("unreadCount")?.toInt() ?: 0)
    }
    open suspend fun get(id: String): ChatSummary = ChatParse.chat(call("GET", "api", "chats", id).obj("chat")) ?: throw ChatsException("Unexpected answer from the server")

    /** Create. With [text] the first message goes with it (plain text only); without, a draft: attach and send the first prompt over the socket (photos). */
    open suspend fun create(text: String?, profile: String?, kind: String? = null, model: ModelRef? = null, thinking: String? = null, project: String? = null, perChatModel: Boolean = false): CreatedChat {
        val o = call("POST", "api", "chats", body = buildJsonObject {
            project?.let { put("project", it) }; if (perChatModel && model != null) put("perChatModel", true)
            if (!text.isNullOrEmpty()) put("text", text); profile?.let { put("profile", it) }; kind?.let { put("kind", it) }; thinking?.let { put("thinking", it) }
            model?.let { put("model", buildJsonObject { put("provider", it.provider); put("modelId", it.modelId) }) }
        })
        return CreatedChat(ChatParse.chat(o.obj("chat")) ?: throw ChatsException("Unexpected answer from the server"), o.bool("draft") == true)
    }

    /** [title] null with [titleNull] true hands naming back to the server. [lastRead] true = now. */
    open suspend fun patch(id: String, title: String? = null, titleNull: Boolean = false, pinned: Boolean? = null, lastRead: Boolean = false): ChatSummary =
        ChatParse.chat(call("PATCH", "api", "chats", id, body = buildJsonObject {
            if (titleNull) put("title", JsonNull) else title?.let { put("title", it) }
            pinned?.let { put("pinned", it) }; if (lastRead) put("lastRead", true)
        }).obj("chat")) ?: throw ChatsException("Unexpected answer from the server")
    open suspend fun delete(id: String): ChatSummary? = ChatParse.chat(call("DELETE", "api", "chats", id).obj("chat"))
    open suspend fun restore(id: String): ChatSummary? = ChatParse.chat(call("POST", "api", "chats", id, "restore").obj("chat"))

    open suspend fun search(q: String, limit: Int = 30, before: String? = null): SearchPage = call("GET", "api", "chats", "search", query = mapOf("profile" to profile(), "q" to q, "limit" to limit.toString(), "before" to before)).let { o ->
        SearchPage(o.arr("results")?.mapNotNull { (it as? JsonObject)?.let(ChatParse::hit) }.orEmpty(), o.str("nextBefore"))
    }

    open suspend fun approvalsLog(limit: Int = 50, before: String? = null): Pair<List<ApprovalEntry>, String?> = call("GET", "api", "approvals", "log", query = mapOf("profile" to profile(), "limit" to limit.toString(), "before" to before)).let { o ->
        (o.arr("entries")?.mapNotNull { (it as? JsonObject)?.let(ChatParse::approval) }.orEmpty()) to o.str("nextBefore")
    }
}

/** Reading the contract's objects. Unknown fields are ignored, missing ones take a quiet default. */
object ChatParse {
    fun chat(o: JsonObject?): ChatSummary? {
        o ?: return null
        val id = o.str("id") ?: return null
        val m = o.obj("model")
        return ChatSummary(
            id = id, title = o.str("title")?.takeIf { it.isNotBlank() } ?: "New chat", kind = kind(o.str("kind")), profileId = o.str("profile"),
            pinned = o.bool("pinned") == true, unread = o.bool("unread") == true, lastAt = o.long("updatedAt") ?: o.long("createdAt") ?: 0L,
            automationId = o.str("automationId"), running = o.bool("running") == true, preview = o.str("preview").orEmpty(),
            model = m?.str("modelId")?.let { ModelRef(m.str("provider").orEmpty(), it) }, deletedAt = o.long("deletedAt"), messageCount = o.long("messageCount")?.toInt() ?: 0,
            titleSource = o.str("titleSource").orEmpty(),
            projectId = o.str("projectId"), engine = o.str("engine"), sessionId = o.str("sessionId")?.takeIf { it.isNotBlank() } ?: id, engineSwitches = o.long("engineSwitches")?.toInt() ?: 0,
        )
    }
    fun kind(s: String?) = when (s) { "auto" -> ChatKind.Auto; "live" -> ChatKind.Live; else -> ChatKind.Chat }

    fun hit(o: JsonObject): SearchHit? {
        val chatId = o.str("chatId") ?: return null
        val ranges = o.arr("ranges")?.mapNotNull { r -> (r as? JsonArray)?.takeIf { it.size == 2 }?.let { a -> val s = (a[0] as? JsonPrimitive)?.content?.toIntOrNull(); val e = (a[1] as? JsonPrimitive)?.content?.toIntOrNull(); if (s != null && e != null) s until e else null } }.orEmpty()
        return SearchHit(chatId, o.str("chatTitle").orEmpty(), kind(o.str("kind")), o.str("snippet").orEmpty(), o.long("ts") ?: 0L, o.str("messageId"), ranges, o.str("match") == "title")
    }

    fun approval(o: JsonObject): ApprovalEntry? {
        val id = o.str("id") ?: return null
        return ApprovalEntry(id, o.str("chatId").orEmpty(), o.str("chatTitle").orEmpty(), o.str("messageId"), o.str("what").orEmpty(), o.str("where").orEmpty(), o.str("result") ?: "pending", o.long("askedAt") ?: 0L, o.long("decidedAt"))
    }
}

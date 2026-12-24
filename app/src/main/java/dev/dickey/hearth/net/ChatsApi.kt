package dev.dickey.hearth.net

import dev.dickey.hearth.data.ApprovalEntry
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatPage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxApproval
import dev.dickey.hearth.data.InboxCounts
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxList
import dev.dickey.hearth.data.InboxMark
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
class ChatsException(message: String, val status: Int = 0, val code: String? = null, val body: JsonObject? = null) : Exception(message) {
    /** Why, in a word the app can act on ("already_answered"); the message is for the person. */
    val reason get() = body?.str("reason")
    /** The question a refused answer was for, as it stands now. */
    val question get() = dev.dickey.hearth.model.QuestionParse.one(body?.obj("question"))
    val offline get() = status == 0
    val oldServer get() = status == 404 && code == null
}

/** What the server says about a created chat: the chat, its session id and whether it is still a draft (no first message yet). */
data class CreatedChat(val chat: ChatSummary, val draft: Boolean)

/** The 1.13 REST routes (hearth-113-contract.md): the chat index, create-on-first-send, search, the approvals log. Open so tests can stand in for the network. */
open class ChatsApi(private val http: OkHttpClient, private val profile: () -> String? = { null }, private val server: suspend () -> ServerConfig?) {
    private val json = "application/json".toMediaType()
    /** The profile the lists are asked for now. Null = not known yet, or a server that lists only one. */
    fun activeProfile(): String? = profile()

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
                    if (!r.isSuccessful) throw ChatsException(o?.str("message") ?: line(r.code), r.code, o?.str("error"), o)
                    o ?: JsonObject(emptyMap())
                }
            } catch (e: IOException) { throw ChatsException("Offline") }
        }
    }

    private fun line(code: Int) = when (code) { 400 -> "That wasn't accepted"; 401 -> "The token was refused"; 404 -> "Not found"; 409 -> "That can't be done now"; 413 -> "That's too big"; else -> "The server had a problem" }

    /** [of]: another profile than the active one. */
    open suspend fun list(limit: Int = 100, before: String? = null, deleted: Boolean = false, of: String? = null): ChatPage = call("GET", "api", "chats", query = mapOf("profile" to (of ?: profile()), "limit" to limit.toString(), "before" to before, "deleted" to if (deleted) "1" else null)).let { o ->
        ChatPage(o.arr("chats")?.mapNotNull { (it as? JsonObject)?.let(ChatParse::chat) }.orEmpty(), o.str("nextBefore"), o.long("unreadCount")?.toInt() ?: 0)
    }
    /** What works in this chat. On a server that cannot say: nothing is known. */
    open suspend fun can(id: String, profile: String): dev.dickey.hearth.model.ChatCan = dev.dickey.hearth.model.ChatCan.of(call("GET", "api", "chats", id, "can", query = mapOf("profile" to profile)))
    /** What changing message [message] (or trying it again) would do. Changes nothing. */
    open suspend fun againAsk(id: String, profile: String, message: String): dev.dickey.hearth.model.AgainAsk = call("GET", "api", "chats", id, "again", query = mapOf("profile" to profile, "message" to message)).let { o ->
        dev.dickey.hearth.model.AgainAsk(o.bool("ok") == true, o.str("message"), o.str("text").orEmpty(), o.bool("mayHaveChanged") == true)
    }
    /** Go on from message [message], with [text] or (null) as it was. The same [requestId] counts once, so a call without an answer can be repeated. */
    open suspend fun again(id: String, profile: String, message: String, requestId: String, text: String?) {
        call("POST", "api", "chats", id, "again", query = mapOf("profile" to profile), body = buildJsonObject { put("messageId", message); put("requestId", requestId); text?.let { put("text", it) } })
    }

    /** Ask about chat [id] without adding to it. The same [requestId] counts once. The answer comes later (`side.changed`). */
    open suspend fun askSide(id: String, profile: String, text: String, requestId: String): dev.dickey.hearth.model.SideQuestion =
        side(call("POST", "api", "chats", id, "side-questions", query = mapOf("profile" to profile), body = buildJsonObject { put("text", text); put("requestId", requestId) }))
    /** Newest first. */
    open suspend fun sides(id: String, profile: String): List<dev.dickey.hearth.model.SideQuestion> =
        call("GET", "api", "chats", id, "side-questions", query = mapOf("profile" to profile)).arr("sideQuestions")?.mapNotNull { dev.dickey.hearth.model.SideQuestion.of(it as? JsonObject) }.orEmpty()
    open suspend fun side(question: String, profile: String): dev.dickey.hearth.model.SideQuestion = side(call("GET", "api", "side-questions", question, query = mapOf("profile" to profile)))
    /** Also stops it while it is being answered. */
    open suspend fun discardSide(question: String, profile: String) { call("DELETE", "api", "side-questions", question, query = mapOf("profile" to profile)) }
    /** Makes it a chat of its own, once: asked again it is the same chat. Its id. */
    open suspend fun sideToChat(question: String, profile: String): String =
        call("POST", "api", "side-questions", question, "chat", query = mapOf("profile" to profile)).obj("chat")?.str("id") ?: throw ChatsException("Unexpected answer from the server")
    private fun side(o: JsonObject) = dev.dickey.hearth.model.SideQuestion.of(o.obj("sideQuestion")) ?: throw ChatsException("Unexpected answer from the server")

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

    // ---- Inbox (PROTOCOL.md "Inbox"). Every call names its profile: nothing here falls back to "the active one".
    /** The Inbox of [profile]. Rows that are not of that profile are dropped, whatever the server sent. */
    open suspend fun inbox(profile: String): InboxList = InboxParse.list(inboxRaw(profile), profile)
    /** The answer as it came, for the copy this phone keeps. */
    open suspend fun inboxRaw(profile: String): JsonObject = call("GET", "api", "inbox", query = mapOf("profile" to profile))
    /** Mark read, put a failure away, end a snooze. 409 `busy` while it works or waits for an approval. */
    open suspend fun settle(id: String, profile: String): ChatSummary? = ChatParse.chat(call("POST", "api", "chats", id, "settle", query = mapOf("profile" to profile)).obj("chat"))
    /** Hide until [until] (epoch ms, checked against the server's clock); null wakes. */
    open suspend fun snooze(id: String, profile: String, until: Long?): ChatSummary? =
        ChatParse.chat(call("POST", "api", "chats", id, "snooze", query = mapOf("profile" to profile), body = buildJsonObject { if (until == null) put("until", JsonNull) else put("until", until) }).obj("chat"))

    // ---- Questions (PROTOCOL.md "Questions"). Every call names its profile.
    /** All that wait in [profile], oldest first; with [chat] that chat's last ones in any state. */
    open suspend fun questions(profile: String, chat: String? = null): List<dev.dickey.hearth.model.Question> =
        dev.dickey.hearth.model.QuestionParse.list(call("GET", "api", "questions", query = mapOf("profile" to profile, "chat" to chat)))
    /** One of the question's own answers, exactly as it was given. The same [requestId] again is the same answer. */
    open suspend fun answerQuestion(id: String, profile: String, answer: String, requestId: String) {
        call("POST", "api", "questions", id, "answer", query = mapOf("profile" to profile), body = buildJsonObject { put("answer", answer); put("requestId", requestId) })
    }

    /** A person's message into a chat, over REST. The same [requestId] again is the same message. Never an answer to an approval. */
    open suspend fun message(chat: String, profile: String, text: String, requestId: String) {
        call("POST", "api", "chats", chat, "messages", query = mapOf("profile" to profile), body = buildJsonObject { put("text", text); put("requestId", requestId) })
    }

    open suspend fun approvalsLog(limit: Int = 50, before: String? = null): Pair<List<ApprovalEntry>, String?> = call("GET", "api", "approvals", "log", query = mapOf("profile" to profile(), "limit" to limit.toString(), "before" to before)).let { o ->
        (o.arr("entries")?.mapNotNull { (it as? JsonObject)?.let(ChatParse::approval) }.orEmpty()) to o.str("nextBefore")
    }
}

/** Reading `GET /api/inbox`. Anything malformed is left out; nothing is guessed. */
object InboxParse {
    fun list(o: JsonObject, profile: String): InboxList {
        val c = o.obj("counts")
        return InboxList(
            at = o.long("at") ?: 0L,
            items = o.arr("items")?.mapNotNull { (it as? JsonObject)?.let(::item) }.orEmpty().filter { it.chat.profileId == profile },
            counts = counts(c), more = o.bool("more") == true,
        )
    }
    fun counts(c: JsonObject?) = InboxCounts(c?.long("needs_you")?.toInt() ?: 0, c?.long("working")?.toInt() ?: 0, c?.long("unseen")?.toInt() ?: 0, c?.long("snoozed")?.toInt() ?: 0)

    fun item(o: JsonObject): InboxItem? {
        val chat = ChatParse.chat(o.obj("chat")) ?: return null
        val id = o.str("id") ?: return null
        val a = o.obj("approval")
        // An approval the app cannot read whole is not shown as something else: the row is left out and the chat still shows it.
        val approval = if (a == null) null else (approval(a) ?: return null)
        return InboxItem(id, chat, o.obj("project")?.str("name")?.takeIf { it.isNotBlank() }, approval, o.long("approvalIndex")?.toInt() ?: 0, o.long("approvalCount")?.toInt() ?: 0,
            dev.dickey.hearth.model.QuestionParse.one(o.obj("question"))?.takeIf { it.waiting })
    }

    fun approval(a: JsonObject): InboxApproval? {
        val id = a.str("id") ?: return null
        val detail = a.str("detail").orEmpty()
        return InboxApproval(
            id, a.str("sessionId").orEmpty(), a.str("tool"), a.str("risk"), a.str("summary").orEmpty(), detail,
            // The same rule as the card in the chat: a server that does not say is taken to have cut long text.
            truncated = a.bool("truncated") ?: (detail.length >= dev.dickey.hearth.feature.chat.ApprovalText.OLD_SERVER_CUT),
            detailLength = a.long("detailLength")?.toInt(), createdAt = iso(a.str("createdAt")), expiresAt = iso(a.str("expiresAt")),
            connector = dev.dickey.hearth.model.ConnectorParse.ask(a),
        )
    }
    private fun iso(s: String?): Long = try { java.time.Instant.parse(s).toEpochMilli() } catch (_: Exception) { 0L }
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
            inbox = o.obj("inbox")?.let { i -> InboxMark(i.str("state"), i.str("reason"), i.long("since"), i.long("snoozedUntil")) },
            reminder = o.obj("reminder")?.let { r -> val at = r.long("at"); val text = r.str("text"); if (at == null || text.isNullOrBlank()) null else dev.dickey.hearth.data.Reminder(text, at, r.long("due") ?: at, r.bool("late") == true) },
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

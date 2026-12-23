package dev.dickey.hearth.inbox

import dev.dickey.hearth.net.parseObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The server's side of the Inbox, in memory (PROTOCOL.md "Inbox"). Two profiles, each with its own rows; every call that
 * changes something is written down in [calls] as "METHOD path?query body". Invented data only.
 */
class FakeInbox {
    /** False = a server from before the Inbox: no `features.inbox`, and its routes are not found. */
    @Volatile var enabled = true
    /** Approval ids that answer "not found" (answered elsewhere, or they ran out). */
    val gone: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val calls = CopyOnWriteArrayList<String>()
    val items = java.util.concurrent.ConcurrentHashMap<String, List<JsonObject>>()
    @Volatile var active = "personal"
    /** Paths whose answer waits until the latch opens (a slow server). The call is written down in [calls] when it arrives. */
    val slow = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()
    /** Paths that answer with this status and an error, whatever was asked. */
    val refuse = java.util.concurrent.ConcurrentHashMap<String, Int>()
    val profiles = listOf("personal" to "Personal", "work" to "Work")

    fun changing(): List<String> = calls.filter { !it.startsWith("GET ") }

    companion object {
        const val T0 = 1798056000000L   // an invented moment: 2 PM on a Wednesday in Chicago
        fun iso(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString()

        fun chat(id: String, title: String, profile: String, state: String?, reason: String? = null, since: Long = T0, snoozedUntil: Long? = null, preview: String = "", kind: String = "chat") = buildJsonObject {
            put("id", id); put("title", title); put("kind", kind); put("profile", profile); put("updatedAt", since); put("createdAt", since); put("preview", preview)
            put("inbox", buildJsonObject { put("state", state); if (reason != null) put("reason", reason); put("since", since); if (snoozedUntil != null) put("snoozedUntil", snoozedUntil) else put("snoozedUntil", JsonNull) })
        }
        fun row(chat: JsonObject, project: String? = null) = buildJsonObject { put("id", chat["id"]!!); put("chat", chat); if (project != null) put("project", buildJsonObject { put("id", "p1"); put("name", project) }) else put("project", JsonNull); put("approval", JsonNull) }
        fun approvalRow(chat: JsonObject, approvalId: String, detail: String, summary: String = "Run a command", index: Int = 1, count: Int = 1, truncated: Boolean? = false, created: Long = T0, tool: String = "bash") = buildJsonObject {
            put("id", "$approvalId"); put("chat", chat); put("project", JsonNull)
            put("approval", buildJsonObject {
                put("id", approvalId); put("sessionId", chat["id"]!!); put("tool", tool); put("risk", "shell"); put("summary", summary); put("detail", detail)
                if (truncated != null) { put("truncated", truncated); put("detailLength", detail.length) }
                put("createdAt", iso(created)); put("expiresAt", iso(created + 3_600_000))
            })
            put("approvalIndex", index); put("approvalCount", count)
        }
    }

    fun list(profile: String): JsonObject {
        val rows = items[profile].orEmpty()
        fun n(state: String) = rows.map { it["chat"] as JsonObject }.count { (it["inbox"] as? JsonObject)?.get("state")?.toString() == "\"$state\"" }
        return buildJsonObject {
            put("at", T0); put("items", JsonArray(rows))
            put("counts", buildJsonObject { put("needs_you", n("needs_you")); put("working", n("working")); put("unseen", n("unseen")); put("snoozed", n("snoozed")) })
            put("more", false)
        }
    }

    fun owns(r: RecordedRequest): Boolean {
        val p = r.url.encodedPath
        return p == "/api/server-info" || p == "/api/profiles" || p == "/api/profiles/active" || p == "/api/inbox" || p == "/api/chats" || p.startsWith("/api/chats/") || p.startsWith("/api/brain/approvals/")
    }

    private fun json(code: Int, o: JsonObject) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun chatOf(id: String): JsonObject? = items.values.flatten().map { it["chat"] as JsonObject }.firstOrNull { it["id"].toString() == "\"$id\"" }

    fun handle(r: RecordedRequest): MockResponse {
        val p = r.url.encodedPath
        val q = r.url.encodedQuery?.let { "?$it" }.orEmpty()
        val body = r.body?.utf8().orEmpty()
        calls += listOf("${r.method} $p$q", body).filter { it.isNotEmpty() && it != "{}" }.joinToString(" ")
        val profile = r.url.queryParameter("profile")
        slow[p]?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        refuse[p]?.let { return json(it, buildJsonObject { put("error", "refused"); put("message", "Refused") }) }
        if (p == "/api/server-info") return json(200, buildJsonObject {
            put("version", if (enabled) "0.31.0" else "0.30.0"); put("profiles", buildJsonObject { put("count", 2) }); put("engines", JsonArray(emptyList())); put("errors", JsonArray(emptyList()))
            put("features", buildJsonObject { if (enabled) put("inbox", 1) })
        })
        if (p == "/api/profiles" && r.method == "GET") return json(200, buildJsonObject {
            put("profiles", JsonArray(profiles.map { (id, name) -> buildJsonObject { put("id", id); put("name", name) } })); put("active", active)
        })
        if (p == "/api/profiles/active" && r.method == "PUT") { active = parseObject(body)?.get("id")?.toString()?.trim('"') ?: active; return json(200, buildJsonObject { put("active", active) }) }
        if (p == "/api/chats" && r.method == "GET") return json(200, buildJsonObject {
            put("chats", JsonArray(items[profile ?: active].orEmpty().map { it["chat"] as JsonObject }.distinctBy { it["id"] })); put("unreadCount", 0)
        })
        val parts = p.removePrefix("/api/").split('/')
        if (parts[0] == "chats" && parts.size == 2 && r.method == "GET") return chatOf(parts[1])?.let { json(200, buildJsonObject { put("chat", it) }) } ?: json(404, buildJsonObject { put("error", "not_found"); put("message", "No such chat") })
        if (parts[0] == "brain" && parts.getOrNull(1) == "approvals" && r.method == "POST") {
            val id = parts[2]
            if (id in gone) return json(404, buildJsonObject { put("error", "not_found"); put("message", "No such approval") })
            // Answered: it leaves the list of its profile.
            items.replaceAll { _, rows -> rows.filter { it["id"].toString() != "\"$id\"" } }
            return json(200, buildJsonObject { put("ok", true) })
        }
        if (!enabled) return MockResponse.Builder().code(404).build()
        if (p == "/api/inbox") return json(200, list(profile ?: active))
        if (parts[0] == "chats" && parts.size == 3 && (parts[2] == "settle" || parts[2] == "snooze") && r.method == "POST") {
            val chat = chatOf(parts[1]) ?: return json(404, buildJsonObject { put("error", "not_found"); put("message", "No such chat") })
            val owner = profile ?: active
            items[owner] = items[owner].orEmpty().filter { (it["chat"] as JsonObject)["id"] != chat["id"] }
            return json(200, buildJsonObject { put("chat", chat) })
        }
        return MockResponse.Builder().code(404).build()
    }
}

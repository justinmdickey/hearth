package dev.dickey.hearth

import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** /api/brain as docs/backend/BRAIN-API.md describes it: same bearer token, items per kind, git-style log, revert, target. */
class FakeBrain(private val token: String) {
    val kinds = listOf("memory", "skills", "automations", "knowledge")
    val items: Map<String, LinkedHashMap<String, JsonObject>> = kinds.associateWith { LinkedHashMap() }
    val log = CopyOnWriteArrayList<JsonObject>()
    val reverted = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<String>()
    @Volatile var target: String? = null
    @Volatile var revertConflict = false
    val access: MutableMap<String, Boolean> = java.util.Collections.synchronizedMap(linkedMapOf("web" to true, "shell" to true, "home_assistant" to false, "homelab_read" to false, "homelab_admin" to false))
    @Volatile var failAccess = false
    /** Home Assistant. The token is kept only to answer GET; it is never returned. [haError] simulates a saved token HA stopped accepting. */
    @Volatile var haToken: String? = null
    @Volatile var haUrl = "http://ha.test:8123"
    @Volatile var haUser: String? = "Sam"
    @Volatile var haError: String? = null
    val haPuts = CopyOnWriteArrayList<JsonObject>()
    /** Pending approvals by id, and what was decided over REST. */
    val approvals = LinkedHashMap<String, JsonObject>()
    val decisions = CopyOnWriteArrayList<Pair<String, String>>()

    /** Saved checklist ticks: "<session>|<entry>:<list>" -> ticks. */
    val checks = java.util.concurrent.ConcurrentHashMap<String, MutableList<Boolean>>()
    @Volatile var failChecks = false

    private val id = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    private val cron = Regex("\\S+ \\S+ \\S+ \\S+ \\S+")

    fun seed(kind: String, id: String, vararg fields: Pair<String, Any>) {
        items.getValue(kind)[id] = buildJsonObject {
            put("id", id); put("kind", kind); put("updated", "2026-12-18T10:00:00.000Z")
            fields.forEach { (k, v) -> if (v is Boolean) put(k, v) else put(k, v.toString()) }
        }
    }

    private fun haJson() = buildJsonObject {
        val t = haToken
        put("connected", t != null && haError == null); put("url", haUrl)
        put("user", if (t != null && haError == null) haUser else null); put("error", if (t != null) haError else null)
    }

    private fun haPut(b: JsonObject?): MockResponse {
        haPuts.add(b ?: JsonObject(emptyMap()))
        val token = b?.str("token"); val url = b?.str("url")
        if (token == null && url == null) return err(400, "bad_request", "Send a token, an address, or both.")
        if (url != null && !Regex("https?://[^/@?#\\s]+.*").matches(url)) return err(400, "bad_request", "The address must start with http:// or https://")
        if (token != null && token.any { it.isWhitespace() }) return err(400, "bad_request", "The token can't contain spaces or line breaks.")
        if (token == null && haToken == null) return err(400, "bad_request", "There is no token yet. Add one first.")
        if (token == "bad") return err(400, "bad_request", "Home Assistant rejected the token. Create a new long-lived access token and try again.")
        if (url != null && url.contains("unreachable")) return err(400, "bad_request", "Can't reach Home Assistant at $url")
        if (token != null) haToken = token
        if (url != null) haUrl = url.trimEnd('/')
        haError = null
        return json(200, haJson())
    }

    private fun accessJson() = buildJsonObject { access.forEach { (k, v) -> put(k, v) } }

    private fun json(code: Int, o: JsonElement) = MockResponse.Builder().code(code).addHeader("content-type", "application/json").body(o.toString()).build()
    private fun err(code: Int, e: String, msg: String = e) = json(code, buildJsonObject { put("error", e); put("message", msg) })

    private fun commit(kind: String, id: String, what: String, author: String = "App") {
        log.add(0, buildJsonObject { put("commit", "c${log.size + 1}"); put("date", "2026-12-18T10:0${log.size % 10}:00.000Z"); put("author", author); put("message", "$what $kind/$id") })
    }

    fun handle(r: RecordedRequest): MockResponse {
        requests.add("${r.method} ${r.url.encodedPath}")
        if (r.headers["Authorization"] != "Bearer $token") return json(401, buildJsonObject { put("error", "unauthorized") })
        val parts = r.url.encodedPath.removePrefix("/api/brain").trim('/').split('/').filter { it.isNotEmpty() }
        val body = r.body?.utf8()?.let { parseObject(it) }
        val method = r.method
        return when {
            parts.isEmpty() -> json(200, buildJsonObject { put("counts", buildJsonObject { kinds.forEach { put(it, items.getValue(it).size) } }) })
            parts[0] == "log" && method == "GET" -> json(200, buildJsonObject { put("commits", JsonArray(log.take(r.url.queryParameter("limit")?.toIntOrNull() ?: 30))) })
            parts[0] == "revert" && method == "POST" -> {
                val c = body?.str("commit") ?: return err(400, "bad_request")
                if (revertConflict) err(409, "conflict", "revert conflicts") else { reverted.add(c); json(200, buildJsonObject { put("ok", true); put("head", "h1") }) }
            }
            parts[0] == "access" && method == "GET" -> json(200, accessJson())
            parts[0] == "access" && method == "PUT" -> {
                if (failAccess) return err(500, "internal", "The server had a problem")
                val b = body ?: return err(400, "bad_request")
                if (b.any { (k, v) -> k !in access || (v as? JsonPrimitive)?.booleanOrNull == null }) return err(400, "bad_request", "unknown key or not a boolean")
                b.forEach { (k, v) -> access[k] = (v as JsonPrimitive).boolean }
                json(200, accessJson())
            }
            parts[0] == "checks" && method == "GET" -> {
                val s = r.url.queryParameter("session") ?: return err(400, "bad_request", "session")
                if (failChecks) return err(503, "unavailable")
                json(200, buildJsonObject { put("checks", buildJsonObject { checks.filterKeys { it.startsWith("$s|") }.forEach { (k, v) -> put(k.substringAfter('|'), kotlinx.serialization.json.JsonArray(v.map { JsonPrimitive(it) })) } }) })
            }
            parts[0] == "checks" && method == "PUT" -> {
                if (failChecks) return err(503, "unavailable")
                val b = body ?: return err(400, "bad_request")
                val list = checks.getOrPut("${b.str("session")}|${b.str("entry")}:${(b["list"] as? JsonPrimitive)?.content}") { java.util.Collections.synchronizedList(ArrayList()) }
                val i = (b["index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: return err(400, "bad_request", "index")
                synchronized(list) { while (list.size <= i) list.add(false); list[i] = b.bool("checked") == true }
                json(200, buildJsonObject { put("ok", true) })
            }
            parts[0] == "ha" && method == "GET" -> json(200, haJson())
            parts[0] == "ha" && method == "PUT" -> haPut(body)
            parts[0] == "ha" && method == "DELETE" -> { haToken = null; haError = null; json(200, haJson()) }
            parts[0] == "approvals" && parts.size == 1 && method == "GET" -> json(200, buildJsonObject { put("approvals", JsonArray(approvals.values.toList())) })
            parts[0] == "approvals" && parts.size == 2 && method == "POST" -> {
                val d = body?.str("decision")
                if (d != "allow" && d != "deny") return err(400, "bad_request", "decision")
                if (approvals.remove(parts[1]) == null) err(404, "not_found", "Not found") else { decisions.add(parts[1] to d); json(200, buildJsonObject { put("ok", true); put("decision", d) }) }
            }
            parts[0] == "target" && method == "GET" -> json(200, buildJsonObject { put("sessionId", target) })
            parts[0] == "target" && method == "PUT" -> { target = body?.str("sessionId"); json(200, buildJsonObject { put("ok", true); put("sessionId", target) }) }
            parts[0] in kinds -> kind(parts[0], parts.getOrNull(1), method, body)
            else -> err(404, "not_found", "Not found")
        }
    }

    private fun kind(kind: String, itemId: String?, method: String, body: JsonObject?): MockResponse {
        val store = items.getValue(kind)
        if (itemId == null) return when (method) {
            "GET" -> json(200, buildJsonObject { put("items", JsonArray(store.values.sortedBy { it.str("id") })) })
            "POST" -> {
                val name = body?.str("name")?.takeIf { it.isNotBlank() } ?: return err(400, "bad_request", "name is required")
                var slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).ifEmpty { "item" }
                var n = 2; val base = slug
                while (slug in store) slug = "$base-${n++}"
                save(kind, slug, body, created = true)?.let { return it }
                json(201, store.getValue(slug))
            }
            else -> err(404, "not_found", "Not found")
        }
        if (!id.matches(itemId)) return err(400, "bad_request", "bad id")
        return when (method) {
            "GET" -> store[itemId]?.let { json(200, it) } ?: err(404, "not_found", "Not found")
            "PUT" -> { save(kind, itemId, body ?: return err(400, "bad_request"), created = itemId !in store)?.let { return it }; json(200, store.getValue(itemId)) }
            "DELETE" -> if (store.remove(itemId) != null) { commit(kind, itemId, "Delete"); json(200, buildJsonObject { put("ok", true) }) } else err(404, "not_found", "Not found")
            else -> err(404, "not_found", "Not found")
        }
    }

    /** Omitted fields keep their current value. Returns an error response, or null when saved. */
    private fun save(kind: String, itemId: String, body: JsonObject, created: Boolean): MockResponse? {
        val store = items.getValue(kind)
        val old = store[itemId]
        val m = LinkedHashMap<String, JsonElement>(old ?: emptyMap())
        body.forEach { (k, v) -> if (k !in listOf("id", "kind", "updated", "whenText", "lastRun", "lastStatus")) m[k] = v }
        if ((m["name"] as? JsonPrimitive)?.content.isNullOrBlank()) return err(400, "bad_request", "name is required")
        if (kind == "automations") {
            if (!cron.matches((m["schedule"] as? JsonPrimitive)?.content.orEmpty())) return err(400, "bad_request", "schedule must be a 5-field cron")
            if ((m["prompt"] as? JsonPrimitive)?.content.isNullOrBlank()) return err(400, "bad_request", "prompt is required")
            m.putIfAbsent("enabled", JsonPrimitive(false)); m.putIfAbsent("tell", JsonPrimitive("always"))
            m["whenText"] = m["schedule"]!!; m["body"] = JsonPrimitive(""); m.putIfAbsent("lastRun", JsonNull); m.putIfAbsent("lastStatus", JsonNull)
        }
        if (kind == "memory") {
            if ((m["description"] as? JsonPrimitive)?.content.isNullOrBlank()) m["description"] = JsonPrimitive((m["body"] as? JsonPrimitive)?.content.orEmpty().lineSequence().firstOrNull().orEmpty())
            m.putIfAbsent("type", JsonPrimitive("fact"))
        }
        if (kind == "skills") m.putIfAbsent("enabled", JsonPrimitive(true))
        m["id"] = JsonPrimitive(itemId); m["kind"] = JsonPrimitive(kind); m["updated"] = JsonPrimitive("2026-12-18T11:00:00.000Z")
        m.putIfAbsent("description", JsonPrimitive("")); m.putIfAbsent("body", JsonPrimitive(""))
        store[itemId] = JsonObject(m)
        commit(kind, itemId, if (created) "Add" else "Update")
        return null
    }
}

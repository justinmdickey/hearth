package dev.dickey.hearth

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The projects routes as projects-api.md describes them, with invented data only: the project list and page, AGENTS.md with
 * version checks, repo search, changes and diffs, checks, ship plans and runs, profile access, per-chat model switches.
 * [enabled] false = a server from before projects (no `features`, 404 without a body on /api/projects).
 */
class FakeProjects(private val token: String = "test-token") {
    @Volatile var enabled = true
    val features = ConcurrentHashMap(mapOf("projects" to 1, "perChatModel" to 1, "profileAccess" to 1, "ship" to 1, "handoff" to 1))
    @Volatile var projectsReady = true
    val projects = java.util.Collections.synchronizedMap(LinkedHashMap<String, JsonObject>())
    /** Project id -> AGENTS.md text (absent = no file) and its version counter. */
    val agentsText = ConcurrentHashMap<String, String>()
    private val agentsRev = ConcurrentHashMap<String, Int>()
    val chats = CopyOnWriteArrayList<JsonObject>()
    /** The own providers that may answer in a Claude Code chat (`features.claudeOwnModels`). */
    val inClaudeChats: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val changes = ConcurrentHashMap<String, JsonObject>()
    val diffs = ConcurrentHashMap<String, JsonObject>()
    val checks = ConcurrentHashMap<String, JsonObject>()
    /** Project id -> its tracker board as the server writes it. */
    val trackers = ConcurrentHashMap<String, JsonObject>()
    val plans = ConcurrentHashMap<String, JsonObject>()
    val ships = ConcurrentHashMap<String, JsonObject>()
    val repoSources = CopyOnWriteArrayList<JsonObject>()
    val repos = CopyOnWriteArrayList<JsonObject>()
    val access = ConcurrentHashMap<String, JsonObject>()
    val instructions = ConcurrentHashMap<String, String>()
    private val instructionsRev = ConcurrentHashMap<String, Int>()
    val drafts = ConcurrentHashMap<String, JsonObject>()
    val handoffs = ConcurrentHashMap<String, JsonObject>()
    val requests = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<JsonObject>()
    /** "METHOD /path" -> an error answered once instead of the real answer. */
    /** How many chats use each provider, for the reply to a switch-off. */
    val chatsUsing = ConcurrentHashMap<String, Int>()
    fun provider(id: String, name: String, kind: String = "custom", enabled: Boolean = true, status: String = "ready", message: String? = null, models: Int = 3, keyHint: String? = null, account: JsonObject? = null, signIn: String? = null): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("kind", kind); put("enabled", enabled); put("status", status); put("message", message?.let(::JsonPrimitive) ?: JsonNull); put("modelCount", models)
        put("keyHint", keyHint?.let(::JsonPrimitive) ?: JsonNull); account?.let { put("account", it) }
        if (kind == "claude") put("signIn", signIn?.let { buildJsonObject { put("how", "server"); put("message", it) } } ?: JsonNull)
    }
    fun account(signedIn: Boolean = true, expiresAt: Long? = null, plan: String? = "team", limits: JsonObject? = null): JsonObject = buildJsonObject {
        put("shared", true); put("signedIn", signedIn); put("expiresAt", expiresAt?.let(::JsonPrimitive) ?: JsonNull); put("plan", plan?.let(::JsonPrimitive) ?: JsonNull); put("limits", limits ?: JsonNull)
    }
    fun window(used: Int?, resetsAt: Long?, exhausted: Boolean = false): JsonObject = buildJsonObject { put("usedPercent", used?.let(::JsonPrimitive) ?: JsonNull); put("resetsAt", resetsAt?.let(::JsonPrimitive) ?: JsonNull); put("exhausted", exhausted) }
    fun login(id: String, name: String, status: String, account: String? = null, message: String? = null): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("status", status); put("account", account?.let(::JsonPrimitive) ?: JsonNull); put("usedFor", "Adding and shipping repos"); put("message", message?.let(::JsonPrimitive) ?: JsonNull)
    }
    fun accessOf(profile: String, providers: List<JsonObject>, logins: List<JsonObject> = emptyList(), blocked: Boolean = false): JsonObject = buildJsonObject {
        put("profile", profile); put("providers", JsonArray(providers)); put("logins", JsonArray(logins)); put("defaultModel", JsonNull); put("defaultModelBlocked", blocked)
    }
    val failOnce = ConcurrentHashMap<String, Pair<Int, JsonObject>>()
    /** "METHOD /path" -> milliseconds to hold the answer. */
    val delays = ConcurrentHashMap<String, Long>()
    private var n = 0

    fun failNext(route: String, status: Int, code: String, message: String, extra: JsonObject? = null) {
        failOnce[route] = status to buildJsonObject { put("error", code); put("message", message); extra?.forEach { (k, v) -> put(k, v) } }
    }

    fun agentsVersion(id: String): String = if (agentsText.containsKey(id)) "v${agentsRev[id] ?: 1}" else "none"
    /** Someone else (an agent, another phone) changes the file on the server. */
    fun writeAgents(id: String, text: String) { agentsText[id] = text; agentsRev.merge(id, 1, Int::plus) }

    fun project(
        id: String, name: String, profile: String = "personal", state: String = "idle", detail: String? = null, archived: Boolean = false,
        files: Int? = 0, additions: Int = 0, deletions: Int = 0, checks: String = "unknown", checksSummary: String? = null, checksSource: String = "command",
        shipped: String? = null, lastWorkedAt: Long? = null, chatCount: Int = 0, updatedAt: Long = 1_798_003_600_000, stateSince: Long? = 1_798_003_600_000,
        repo: String? = null, clonePercent: Int? = null, cloneFailed: String? = null, ship: JsonObject? = null, agentsLines: Int = 0, lastChatId: String? = null,
    ): JsonObject = buildJsonObject {
        put("id", id); put("profile", profile); put("name", name); val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-'); put("slug", slug)
        put("folder", "/workspace/projects/$slug"); put("folderLabel", profile.replaceFirstChar { it.uppercase() } + " / " + slug); put("archived", archived)
        put("createdAt", 1_798_000_000_000); put("updatedAt", updatedAt); put("state", state); stateSince?.let { put("stateSince", it) }; put("stateDetail", prim(detail))
        lastWorkedAt?.let { put("lastWorkedAt", it) }; lastChatId?.let { put("lastChatId", it) }; put("chatCount", chatCount); put("model", JsonNull)
        put("repo", repo?.let { buildJsonObject { put("source", "github"); put("fullName", it); put("private", true); put("url", "https://example.com/$it"); put("defaultBranch", "main") } } ?: JsonNull)
        put("clone", when { cloneFailed != null -> buildJsonObject { put("status", "failed"); put("stage", "receiving"); put("percent", JsonNull); put("message", cloneFailed) }
            state == "cloning" -> buildJsonObject { put("status", "cloning"); put("stage", "receiving"); put("percent", prim(clonePercent)); put("message", JsonNull) }
            else -> JsonNull })
        put("changes", files?.let { buildJsonObject { put("files", it); put("additions", additions); put("deletions", deletions); put("untracked", 0); put("at", updatedAt) } } ?: JsonNull)
        put("checks", buildJsonObject { put("status", checks); put("source", checksSource); put("summary", prim(checksSummary)); put("at", updatedAt) })
        put("lastShipped", shipped?.let { buildJsonObject { put("version", it); put("at", 1_797_000_000_000) } } ?: JsonNull)
        put("ship", ship ?: JsonNull)
        put("agents", buildJsonObject { put("exists", agentsLines > 0); put("version", if (agentsLines > 0) "v1" else "none"); put("lines", agentsLines) })
    }.also { projects[id] = it; if (ship != null) ships[id] = ship }

    /** Auto ship on project [id] as the server writes it. [version] is what the release files are now; the PATCH refuses a yes to another one. */
    fun autoShip(id: String, on: Boolean = false, version: String = "rf1", changed: List<String> = emptyList()): JsonObject {
        val p = projects[id]!!
        return JsonObject(p + mapOf("autoShip" to JsonPrimitive(on), "autoShipPaused" to JsonPrimitive(on && changed.isNotEmpty()), "releaseFiles" to releaseFiles(version, changed),
            "updatedAt" to JsonPrimitive((p["updatedAt"] as JsonPrimitive).content.toLong() + 1000))).also { projects[id] = it }
    }
    private fun releaseFiles(version: String, changed: List<String>) = buildJsonObject { put("version", version); put("changed", JsonArray(changed.map(::JsonPrimitive))) }

    /** One changed file as the contract lists it. */
    fun file(path: String, additions: Int = 1, deletions: Int = 0, status: String = "modified", binary: Boolean = false, oldPath: String? = null): JsonObject = buildJsonObject {
        put("path", path); put("status", status); put("additions", additions); put("deletions", deletions); put("binary", binary); put("oldPath", prim(oldPath))
    }
    /** The answer of GET changes for [id], kept for the route. */
    fun changesOf(id: String, vararg files: JsonObject, fingerprint: String = "fp1", base: String = "default-branch", isRepo: Boolean = true, total: Int? = null, at: Long = 1_798_003_600_000): JsonObject = buildJsonObject {
        put("isRepo", isRepo); put("branch", "one-page"); put("detached", false); put("head", "4c1d2e7")
        put("base", buildJsonObject { put("kind", base); put("ref", "main"); put("commit", "1a2b3c4") })
        put("files", buildJsonArray { files.forEach { add(it) } })
        put("totals", buildJsonObject { put("files", total ?: files.size); put("additions", files.sumOf { (it["additions"] as JsonPrimitive).content.toInt() }); put("deletions", files.sumOf { (it["deletions"] as JsonPrimitive).content.toInt() }); put("untracked", 0) })
        put("truncated", total != null && total > files.size); put("worktrees", JsonArray(emptyList())); put("fingerprint", fingerprint); put("at", at)
        if (!isRepo) put("message", "This folder is not a git repository.")
    }.also { changes[id] = it }
    fun diffOf(id: String, path: String, diff: String, status: String = "modified", binary: Boolean = false, truncated: Boolean = false): JsonObject = buildJsonObject {
        put("path", path); put("status", status); put("binary", binary); put("truncated", truncated); put("diff", diff)
        put("additions", diff.lines().count { it.startsWith("+") }); put("deletions", diff.lines().count { it.startsWith("-") })
    }.also { diffs["$id:$path"] = it }
    /** The answer of GET checks for [id]. */
    fun checksOf(
        id: String, status: String = "passed", source: String = "command", summary: String? = "42 tests · 2 min", command: String? = "npm test", failures: List<String> = emptyList(), output: String = "",
        stale: Boolean = false, reason: String? = null, accepted: Boolean? = if (source == "command") true else null, last: String? = null, testBuild: JsonObject? = null,
    ): JsonObject = buildJsonObject {
        put("status", status); put("source", source); put("stale", stale); put("summary", prim(summary)); put("command", prim(command))
        put("failures", buildJsonArray { failures.forEach { add(JsonPrimitive(it)) } }); put("output", output); put("startedAt", 1_798_003_400_000); put("finishedAt", 1_798_003_500_000)
        put("fingerprint", "fp1"); put("url", JsonNull); put("reason", prim(reason)); put("accepted", accepted?.let { JsonPrimitive(it) } ?: JsonNull)
        last?.let { put("last", buildJsonObject { put("status", it); put("finishedAt", 1_798_003_000_000) }) }
        put("testBuild", testBuild ?: buildJsonObject { put("status", "unknown"); put("source", "none") })
    }.also { checks[id] = it }

    fun shipRun(id: String = "ship_1", version: String? = "1.4.0", status: String = "running", vararg steps: Pair<String, String>, message: String? = null, stopRequested: Boolean = false, finishedAt: Long? = null): JsonObject = buildJsonObject {
        put("id", id); put("planId", "plan_1"); put("version", prim(version)); put("status", status); put("startedAt", 1_798_003_800_000)
        put("finishedAt", prim(finishedAt)); put("stopRequested", stopRequested); put("message", prim(message))
        put("steps", buildJsonArray { steps.forEachIndexed { i, (title, st) -> add(buildJsonObject { put("n", i + 1); put("title", title); put("status", st); put("output", if (st == "failed") "error: could not publish" else "") }) } })
    }

    fun plan(id: String = "plan_1", canShip: Boolean = true, version: String? = "1.4.0", blockers: List<Pair<String, String>> = emptyList(), vararg steps: Pair<String, String>): JsonObject = buildJsonObject {
        put("planId", id); put("canShip", canShip); put("version", prim(version)); put("versionSource", "agents-md"); put("source", "agents-md")
        put("blockers", buildJsonArray { blockers.forEach { (c, m) -> add(buildJsonObject { put("code", c); put("message", m) }) } })
        put("steps", buildJsonArray { steps.forEachIndexed { i, (t, c) -> add(buildJsonObject { put("n", i + 1); put("title", t); put("command", c) }) } })
        put("fingerprint", "fp1"); put("checks", buildJsonObject { put("status", "passed"); put("source", "command"); put("summary", "42 tests · 2 min") }); put("warnings", JsonArray(emptyList()))
        put("createdAt", 1_798_003_700_000); put("expiresAt", 1_798_004_600_000)
    }

    fun chat(id: String, title: String, project: String? = null, profile: String = "personal", engine: String = "durable", sessionId: String = id, updatedAt: Long = 1_798_003_000_000, running: Boolean = false): JsonObject = buildJsonObject {
        put("id", id); put("title", title); put("profile", profile); put("kind", "chat"); put("updatedAt", updatedAt); put("createdAt", updatedAt); put("running", running)
        put("projectId", prim(project)); put("engine", engine); put("sessionId", sessionId); put("engineSwitches", if (sessionId == id) 0 else 1)
    }.also { c -> chats.removeAll { it.str("id") == id }; chats.add(c) }

    private fun prim(v: Any?): kotlinx.serialization.json.JsonElement = when (v) { null -> JsonNull; is String -> JsonPrimitive(v); is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) }
    private fun json(code: Int, o: JsonObject) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(asSent(o).toString()).build()
    /** A project says of its ship only which run and how it stands, in answers and in pushes; the steps are at GET ../ship and in `projects.ship`. */
    fun brief(p: JsonObject): JsonObject = p.obj("ship")?.let { s -> JsonObject(p + ("ship" to JsonObject(s.filterKeys { it in setOf("id", "status", "version", "startedAt", "finishedAt") }))) } ?: p
    private fun asSent(o: JsonObject): JsonObject = JsonObject(o.mapValues { (k, v) -> if (k == "project" && v is JsonObject) brief(v) else if (k == "projects" && v is JsonArray) JsonArray(v.map { (it as? JsonObject)?.let(::brief) ?: it }) else v })
    private fun ok(o: JsonObject) = json(200, o)
    private fun err(code: Int, e: String, m: String, extra: JsonObject? = null) = json(code, buildJsonObject { put("error", e); put("message", m); extra?.forEach { (k, v) -> put(k, v) } })
    private fun gone() = err(404, "not_found", "That project is no longer on the server.")

    fun owns(r: RecordedRequest): Boolean {
        val p = r.url.encodedPath
        if (p == "/api/projects" || p.startsWith("/api/projects/")) return true
        if (!enabled) return false
        return p == "/api/server-info" || Regex("/api/profiles/[^/]+/(repos|access|instructions)").matches(p) || Regex("/api/profiles/[^/]+/connectors(/.*)?").matches(p) || Regex("/api/chats/[^/]+/(project-draft|model|sessions)").matches(p)
    }

    /** A MockWebServer that only serves these routes. */
    fun server(): MockWebServer = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (owns(request) || request.url.encodedPath == "/api/server-info") handle(request) else MockResponse.Builder().code(404).build() }
        s.start()
    }

    fun handle(r: RecordedRequest): MockResponse {
        val path = r.url.encodedPath
        val route = "${r.method} $path"
        requests.add(route + (r.url.encodedQuery?.let { "?$it" } ?: ""))
        if (r.headers["Authorization"] != "Bearer $token") return err(401, "unauthorized", "The token was refused")
        val body = r.body?.utf8()?.takeIf { it.isNotBlank() }?.let { parseObject(it) }
        body?.let { bodies.add(it) }
        delays[route]?.let { Thread.sleep(it) }
        failOnce.remove(route)?.let { return json(it.first, it.second) }
        val parts = path.removePrefix("/api/").split('/').filter { it.isNotEmpty() }.map { java.net.URLDecoder.decode(it, "UTF-8") }
        if (parts == listOf("server-info")) return ok(buildJsonObject {
            put("version", if (enabled) "0.30.0" else "0.26.0"); put("profiles", buildJsonObject { put("count", 2) }); put("engines", JsonArray(emptyList())); put("errors", JsonArray(emptyList()))
            if (enabled) put("features", buildJsonObject { features.forEach { (k, v) -> put(k, v) }; put("projectsReady", projectsReady); if (!projectsReady) put("projectsReason", "The sandbox on the server needs an update before Claude can work in projects.") })
        })
        if (!enabled) return MockResponse.Builder().code(404).build()
        return when (parts[0]) {
            "projects" -> projectRoutes(parts.drop(1), r, body)
            "profiles" -> if (parts.getOrNull(2) == "connectors") connectorRoutes(parts[1], parts.drop(3), r, body) else profiles(parts[1], parts[2], r, body)
            "chats" -> chatRoutes(parts[1], parts[2], body)
            else -> MockResponse.Builder().code(404).build()
        }
    }

    // ---- connectors: profile -> id -> connector with its tools
    val connectors = ConcurrentHashMap<String, MutableList<JsonObject>>()
    /** Profile -> why it has none: the reason and the sentence. */
    val connectorsOff = ConcurrentHashMap<String, Pair<String, String>>()
    /** What the sign-in call answers with, whatever it is. */
    /** The server's words when it does not take a permission (409). */
    @Volatile var alwaysRefused: String? = null
    @Volatile var signInUrl: String? = "https://claude.ai/settings/connectors"
    @Volatile var connectorsCheckedAt: Long? = System.currentTimeMillis()

    fun connectorTool(name: String, readOnly: Boolean = false, destructive: Boolean = false, always: Boolean = false, can: Boolean = !readOnly && !destructive): JsonObject = buildJsonObject {
        put("name", name); put("readOnly", readOnly); put("destructive", destructive); put("asks", !readOnly && !always); put("alwaysAllowed", always); put("canAlwaysAllow", can)
    }
    fun connector(name: String, state: String = "ready", on: Boolean = state != "off", message: String? = null, tools: List<JsonObject> = emptyList(), canSignIn: Boolean = state == "needs_sign_in", id: String = name.replace(' ', '_')): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("state", state); put("message", message?.let(::JsonPrimitive) ?: JsonNull); put("on", on); put("toolCount", tools.size)
        put("readOnlyToolCount", tools.count { it.bool("readOnly") == true }); put("lastSeenAt", 1790000000000); put("canSignIn", canSignIn); put("blocked", state == "blocked")
        put("alwaysAllowed", JsonArray(tools.filter { it.bool("alwaysAllowed") == true }.map { it["name"]!! })); put("tools", JsonArray(tools))
    }
    /** The default of each profile; the connectors in [connectorsFollow] ("profile/id") follow it. */
    val connectorsNew = java.util.concurrent.ConcurrentHashMap<String, String>()
    val connectorsFollow: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun connectorList(profile: String): JsonObject = buildJsonObject {
        val off = connectorsOff[profile]
        put("profile", profile); put("available", off == null); put("reason", off?.first?.let(::JsonPrimitive) ?: JsonNull); put("message", off?.second?.let(::JsonPrimitive) ?: JsonNull)
        put("newConnectors", connectorsNew[profile] ?: "off"); put("checkedAt", connectorsCheckedAt?.let(::JsonPrimitive) ?: JsonNull); put("checking", false)
        put("connectors", JsonArray(if (off != null) emptyList() else connectors[profile].orEmpty().map { JsonObject(it - "tools" + ("followsDefault" to JsonPrimitive("$profile/${it.str("id")}" in connectorsFollow))) }))
    }
    private fun connectorRoutes(profile: String, parts: List<String>, r: RecordedRequest, body: JsonObject?): MockResponse {
        if ((features["connectors"] ?: 0) == 0) return MockResponse.Builder().code(404).build()
        if (parts.isEmpty() && r.method == "PATCH") {
            val v = body?.str("newConnectors")?.takeIf { it == "on" || it == "off" } ?: return err(400, "bad_request", "Send newConnectors: on or off.")
            connectorsNew[profile] = v
            connectors[profile]?.replaceAll { if ("$profile/${it.str("id")}" in connectorsFollow) JsonObject(it + mapOf("on" to JsonPrimitive(v == "on"), "state" to JsonPrimitive(if (v == "on") "ready" else "off"))) else it }
        }
        if (parts.isEmpty()) return ok(connectorList(profile))
        val all = connectors[profile] ?: return err(404, "not_found", "No such connector.")
        val i = all.indexOfFirst { it.str("id") == parts[0] }
        if (i < 0) return err(404, "not_found", "No such connector.")
        val cur = all[i]
        val me = "$profile/${parts[0]}"
        fun follows() = "followsDefault" to JsonPrimitive(me in connectorsFollow)
        fun save(next: JsonObject) = next.also { all[i] = it }
        fun with(vararg f: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(cur + f)
        return when {
            parts.size == 1 && r.method == "GET" -> ok(buildJsonObject { put("connector", JsonObject(cur + follows())) })
            parts.size == 1 && r.method == "PATCH" -> {
                val back = body?.bool("followsDefault") == true && (features["connectorDefault"] ?: 0) > 0
                val on = if (back) connectorsNew[profile] == "on" else body?.bool("on") ?: return err(400, "bad_request", "Send on.")
                if (back) connectorsFollow += me else connectorsFollow -= me
                val was = cur.bool("on") == true
                val next = save(with("on" to JsonPrimitive(on), "state" to JsonPrimitive(if (on) "ready" else "off")))
                ok(buildJsonObject { put("connector", JsonObject(next - "tools" + follows())); put("applies", if (on && !(back && was)) "next_message" else "now") })
            }
            parts[1] == "sign-in" -> ok(buildJsonObject { signInUrl?.let { put("url", it) }; put("message", "Sign in on claude.ai, then check again.") })
            parts[1] == "check" -> { val next = save(with("state" to JsonPrimitive("ready"), "canSignIn" to JsonPrimitive(false), "message" to JsonNull)); ok(buildJsonObject { put("connector", JsonObject(next - "tools" + follows())); put("message", "${cur.str("name")} is ready, with 9 tools.") }) }
            parts[1] == "always" && r.method == "PUT" && alwaysRefused != null -> err(409, "conflict", alwaysRefused!!)
            parts[1] == "always" && r.method == "PUT" -> {
                val tool = body?.str("tool"); val allow = body?.bool("allow") == true
                val next = save(with("tools" to JsonArray(cur.arr("tools").orEmpty().map { t -> t as JsonObject; if (t.str("name") == tool) JsonObject(t + mapOf("alwaysAllowed" to JsonPrimitive(allow), "asks" to JsonPrimitive(!allow))) else t })))
                ok(buildJsonObject { put("connector", JsonObject(next + follows())) })
            }
            else -> err(400, "bad_request", "No such call.")
        }
    }

    private fun projectRoutes(parts: List<String>, r: RecordedRequest, body: JsonObject?): MockResponse {
        val method = r.method
        if (parts.isEmpty()) return when (method) {
            "GET" -> {
                val profile = r.url.queryParameter("profile"); val archived = r.url.queryParameter("archived") == "1"
                ok(buildJsonObject { put("projects", JsonArray(synchronized(projects) { projects.values.filter { (profile == null || it.str("profile") == profile) && (it.bool("archived") == true) == archived } })) })
            }
            "POST" -> create(body ?: return err(400, "bad_request", "Send a name or a repo."))
            else -> err(400, "bad_request", "No such call.")
        }
        val id = parts[0]
        val p = projects[id] ?: return gone()
        return when (parts.getOrNull(1)) {
            null -> when (method) {
                "GET" -> ok(buildJsonObject { put("project", p); put("chats", JsonArray(chats.filter { it.str("projectId") == id }.sortedByDescending { it["updatedAt"].toString() })); put("git", if (p.str("state") == "cloning") JsonNull else buildJsonObject { put("isRepo", true); put("branch", "main"); put("detached", false); put("head", "abc1234"); put("worktrees", JsonArray(emptyList())) }) })
                "DELETE" -> if (p.obj("clone")?.str("status") == "failed") { projects.remove(id); ok(buildJsonObject { put("ok", true); put("removed", id) }) }
                    else err(409, "conflict", "Only a project whose download never finished can be removed. Archive it instead.")
                "PATCH" -> {
                    val b = body ?: return err(400, "bad_request", "Nothing to change.")
                    if (b.bool("archived") == true && p.str("state") in setOf("working", "cloning")) return err(409, "busy", "This project is working. Archive it when it has finished.")
                    b.str("name")?.let { if (it.isBlank() || it.length > 60) return err(400, "bad_request", "A name is 1 to 60 characters.") }
                    b["autoShip"]?.let { v ->
                        val on = (v as? JsonPrimitive)?.booleanOrNull ?: return err(400, "bad_request", "autoShip is true or false")
                        val files = p.obj("releaseFiles") ?: return err(400, "bad_request", "unknown field autoShip")
                        val seen = b.str("releaseFiles")
                        if (!on && seen != null) return err(400, "bad_request", "releaseFiles goes with a yes")
                        if (on && seen != files.str("version")) return err(409, "conflict", "The files that decide how this ships changed since you looked. Look again, then switch it on.", buildJsonObject { put("releaseFiles", files) })
                        return ok(buildJsonObject { put("project", autoShip(id, on, files.str("version")!!)) })
                    }
                    val next = JsonObject(p + b.filterKeys { it in setOf("name", "archived", "model") } + ("updatedAt" to JsonPrimitive((p["updatedAt"] as JsonPrimitive).content.toLong() + 1000)))
                    projects[id] = next; ok(buildJsonObject { put("project", next) })
                }
                else -> err(400, "bad_request", "No such call.")
            }
            "agents" -> if (method == "GET") ok(agentsJson(id)) else {
                val b = body ?: return err(400, "bad_request", "Send the text.")
                val text = b.str("text") ?: return err(400, "bad_request", "Send the text.")
                if (text.length > 200_000) return err(413, "too_large", "AGENTS.md can be at most 200,000 characters.")
                if (b.str("baseVersion") != agentsVersion(id)) return err(409, "conflict", "AGENTS.md changed on the server since you opened it.", buildJsonObject { put("current", agentsJson(id)) })
                writeAgents(id, text); ok(agentsJson(id))
            }
            "to-chats" -> {
                if (p.str("state") == "working") return err(409, "busy", "A chat in this project is working. Try again when it has finished.")
                if (p.obj("clone") != null) return err(409, "conflict", "This project never finished downloading. Remove it instead.")
                val mine = chats.filter { it.str("projectId") == id }.map { JsonObject(it + ("projectId" to JsonNull)) }
                chats.removeAll { it.str("projectId") == id }; chats.addAll(mine)
                val next = JsonObject(p + ("archived" to JsonPrimitive(true)) + ("chatCount" to JsonPrimitive(0)) + ("updatedAt" to JsonPrimitive((p["updatedAt"] as JsonPrimitive).content.toLong() + 1000)))
                projects[id] = next; ok(buildJsonObject { put("project", next); put("chats", JsonArray(mine)) })
            }
            "clone" -> if (p.obj("clone")?.str("status") != "failed") err(409, "conflict", "This project is already downloaded.") else {
                val next = JsonObject(p + mapOf("state" to JsonPrimitive("cloning"), "stateDetail" to JsonNull, "clone" to buildJsonObject { put("status", "running"); put("stage", "Preparing"); put("percent", 0) }, "updatedAt" to JsonPrimitive((p["updatedAt"] as JsonPrimitive).content.toLong() + 1000)))
                projects[id] = next; json(202, buildJsonObject { put("project", next) })
            }
            "agents-draft" -> ok(buildJsonObject { put("agentsMd", "# ${p.str("name")}\n\n## How to work here\n\nA small web page.\n"); put("drafted", "model"); put("exists", agentsText[id] != null); put("version", agentsVersion(id)) })
            "repo" -> if (p.obj("repo") != null) err(409, "conflict", "This project already has a repo.") else {
                val next = JsonObject(p + mapOf("repo" to buildJsonObject { put("source", "github"); put("fullName", "sam/" + p.str("slug")); put("private", true) }, "updatedAt" to JsonPrimitive((p["updatedAt"] as JsonPrimitive).content.toLong() + 1000)))
                projects[id] = next; ok(buildJsonObject { put("project", next) })
            }
            "tracker" -> ok(buildJsonObject { put("tracker", trackers[id] ?: buildJsonObject { put("projectId", id); put("rev", 0); put("updatedAt", 0L); put("tasks", JsonArray(emptyList())); put("agents", JsonArray(emptyList())) }) })
            "changes" -> ok(changes[id] ?: buildJsonObject { put("isRepo", true); put("files", JsonArray(emptyList())); put("totals", buildJsonObject { put("files", 0) }); put("fingerprint", "fp0") })
            "diff" -> diffs["$id:${r.url.queryParameter("path")}"]?.let(::ok) ?: err(404, "not_found", "That file is no longer changed.")
            "checks" -> if (parts.getOrNull(2) == "run") {
                if (checks[id]?.bool("accepted") == false) err(409, "not_accepted", "Read and accept the checks command first.") else json(202, buildJsonObject { put("status", "running") })
            } else if (parts.getOrNull(2) == "accept") {
                val cur = checks[id] ?: return err(409, "conflict", "There is no command to accept.")
                if (body?.str("command") != cur.str("command")) err(409, "conflict", "The command changed. Read it again.", buildJsonObject { put("current", cur) })
                else { val next = JsonObject(cur + mapOf("accepted" to JsonPrimitive(true), "reason" to JsonPrimitive("not_run"))); checks[id] = next; ok(next) }
            } else ok(checks[id] ?: buildJsonObject { put("status", "unknown"); put("source", "none") })
            "ship" -> when (parts.getOrNull(2)) {
                null -> ok(buildJsonObject { put("ship", ships[id] ?: JsonNull) })
                "plan" -> plans[id]?.let(::ok) ?: err(409, "no_plan", "AGENTS.md does not say how to ship this project. Add a Ship section, then try again.")
                "run" -> {
                    val plan = plans[id] ?: return err(409, "plan_expired", "That plan is too old. Look at the steps again.")
                    if (body?.str("planId") != plan.str("planId")) return err(409, "plan_expired", "That plan is too old. Look at the steps again.")
                    val run = shipRun(version = plan.str("version"), status = "running", steps = plan.arr("steps")!!.map { (it as JsonObject).str("title")!! to "pending" }.toTypedArray())
                    ships[id] = run; json(202, buildJsonObject { put("ship", run) })
                }
                "stop" -> { val run = ships[id] ?: return err(409, "conflict", "Nothing is shipping."); val next = JsonObject(run + ("stopRequested" to JsonPrimitive(true))); ships[id] = next; ok(buildJsonObject { put("ship", next) }) }
                else -> err(404, "not_found", "No such call.")
            }
            else -> err(404, "not_found", "No such call.")
        }
    }

    private fun agentsJson(id: String) = buildJsonObject { val t = agentsText[id]; put("exists", t != null); put("text", t.orEmpty()); put("version", agentsVersion(id)); put("lines", t?.lines()?.size ?: 0); put("bytes", t?.toByteArray()?.size ?: 0) }

    private fun create(b: JsonObject): MockResponse {
        val repo = b.obj("repo"); val from = b.str("fromChat")
        val name = b.str("name") ?: repo?.str("fullName")?.substringAfterLast('/') ?: return err(400, "bad_request", "A project needs a name.")
        if (name.isBlank() || name.length > 60) return err(400, "bad_request", "A name is 1 to 60 characters.")
        if (synchronized(projects) { projects.values.any { it.str("name") == name && it.str("profile") == (b.str("profile") ?: "personal") } }) return err(409, "conflict", "A project called $name already exists here.")
        val id = "p_new${++n}"
        val p = project(id, name, profile = b.str("profile") ?: "personal", state = if (repo != null) "cloning" else "idle", repo = repo?.str("fullName"), clonePercent = if (repo != null) 0 else null, files = if (repo != null) null else 0, chatCount = if (from != null) 1 else 0)
        b.str("agentsMd")?.let { writeAgents(id, it) }
        val chat = from?.let { cid -> chats.firstOrNull { it.str("id") == cid }?.let { JsonObject(it + ("projectId" to JsonPrimitive(id))) }?.also { c -> chats.removeAll { it.str("id") == cid }; chats.add(c) } }
        return json(201, buildJsonObject { put("project", p); if (from != null) { put("chat", chat ?: JsonNull); if (b.bool("createRepo") == true && repoError != null) put("repoError", repoError); if (b.bool("copyFiles") == true) put("filesCopied", buildJsonObject { put("count", 3); put("skipped", JsonArray(emptyList())) }) } })
    }
    /** What creating the GitHub repo answers when "Also create a GitHub repo" is on and it fails. */
    @Volatile var repoError: String? = null

    private fun profiles(profile: String, what: String, r: RecordedRequest, body: JsonObject?): MockResponse = when (what) {
        "repos" -> {
            val q = r.url.queryParameter("q").orEmpty()
            ok(buildJsonObject { put("sources", JsonArray(repoSources.toList())); put("repos", JsonArray(repos.filter { it.str("fullName").orEmpty().contains(q, ignoreCase = true) })) })
        }
        "access" -> {
            val cur = access[profile] ?: return err(404, "not_found", "No such profile.")
            if (r.method == "GET") ok(cur) else {
                body?.bool("accountConnectors")?.let { on -> if (on) connectorsOff.remove(profile) else connectorsOff[profile] = "account_connectors_off" to "The Claude account's connectors are switched off for this profile."; return ok(cur) }
                val want = body?.obj("providers") ?: return err(400, "bad_request", "Send the switches.")
                if (want.keys.any { k -> cur.arr("providers")!!.none { (it as JsonObject).str("id") == k } }) return err(400, "bad_request", "No such provider.")
                val next = JsonObject(cur + ("providers" to JsonArray(cur.arr("providers")!!.map { p -> p as JsonObject; (want[p.str("id")] as? JsonPrimitive)?.booleanOrNull?.let { JsonObject(p + ("enabled" to JsonPrimitive(it))) } ?: p })))
                access[profile] = next
                ok(JsonObject(next + ("chatsUsing" to buildJsonObject { want.forEach { (k, v) -> if ((v as? JsonPrimitive)?.booleanOrNull == false) put(k, chatsUsing[k] ?: 0) } })))
            }
        }
        "instructions" -> {
            fun cur() = buildJsonObject { put("text", instructions[profile].orEmpty()); put("version", "i${instructionsRev[profile] ?: 1}") }
            if (r.method == "GET") ok(cur()) else {
                val base = body?.str("baseVersion")
                if (base != null && base != "i${instructionsRev[profile] ?: 1}") err(409, "conflict", "The instructions changed on the server since you opened them.", buildJsonObject { put("current", cur()) })
                else { instructions[profile] = body?.str("text").orEmpty(); instructionsRev.merge(profile, 2, Int::plus); ok(cur()) }
            }
        }
        else -> MockResponse.Builder().code(404).build()
    }

    private fun chatRoutes(id: String, what: String, body: JsonObject?): MockResponse {
        val chat = chats.firstOrNull { it.str("id") == id } ?: return err(404, "not_found", "That chat is no longer on the server.")
        return when (what) {
            "project-draft" -> ok(drafts[id] ?: buildJsonObject { put("name", chat.str("title").orEmpty()); put("slug", "new-project"); put("folderLabel", "Personal / new-project"); put("agentsMd", "# ${chat.str("title")}\n"); put("drafted", "template") })
            "model" -> {
                val provider = body?.str("provider") ?: return err(400, "bad_request", "Send a model.")
                val engine = if (provider == "claude-code" || chat.str("engine") == "claude-code" && provider in inClaudeChats) "claude-code" else "durable"
                val switched = engine != chat.str("engine")
                val next = JsonObject(chat + mapOf("engine" to JsonPrimitive(engine), "model" to buildJsonObject { put("provider", provider); put("modelId", body?.str("modelId").orEmpty()) },
                    "sessionId" to JsonPrimitive(if (switched) "$id-s${++n}" else chat.str("sessionId").orEmpty()), "engineSwitches" to JsonPrimitive((chat["engineSwitches"]?.toString()?.toIntOrNull() ?: 0) + if (switched) 1 else 0)))
                chats.removeAll { it.str("id") == id }; chats.add(next)
                ok(buildJsonObject { put("chat", next); put("switched", switched); put("handoff", if (switched) handoffs[id] ?: JsonNull else JsonNull) })
            }
            "sessions" -> ok(buildJsonObject {
                put("sessions", buildJsonArray { if (chat.str("sessionId") != id) add(buildJsonObject { put("sessionId", id); put("engine", "claude-code"); put("startedAt", 1_798_000_000_000); put("endedAt", 1_798_003_900_000); put("active", false) })
                    add(buildJsonObject { put("sessionId", chat.str("sessionId")); put("engine", chat.str("engine")); put("startedAt", 1_798_003_900_000); put("endedAt", JsonNull); put("active", true) }) })
                put("handoffs", buildJsonArray { handoffs[id]?.let { add(it) } })
            })
            else -> MockResponse.Builder().code(404).build()
        }
    }
}

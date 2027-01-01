package dev.dickey.hearth.net

import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.AgentsFile
import dev.dickey.hearth.model.ChatSessions
import dev.dickey.hearth.model.ConnectorChange
import dev.dickey.hearth.model.ConnectorList
import dev.dickey.hearth.model.ConnectorParse
import dev.dickey.hearth.model.FileDiff
import dev.dickey.hearth.model.GitInfo
import dev.dickey.hearth.model.Handoff
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ProfileAccess
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectChanges
import dev.dickey.hearth.model.ProjectChecks
import dev.dickey.hearth.model.ProjectDraft
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.RepoSearch
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ShipPlan
import dev.dickey.hearth.model.ProjectTracker
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.model.TrackerParse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * A projects call failed. [code] is the server's error code, [status] 0 = could not reach it. [body] is the whole answer:
 * a save refused with `conflict` carries the text now on the server in `current`.
 */
class ProjectsException(message: String, val status: Int = 0, val code: String? = null, val body: JsonObject? = null) : Exception(message) {
    val offline get() = status == 0
    /** A server from before projects: 404 with no error code. */
    val oldServer get() = status == 404 && code == null
    val conflict get() = code == "conflict"
}

data class ProjectDetail(val project: Project, val chats: List<ChatSummary>, val git: GitInfo?)
data class CreatedProject(val project: Project, val chat: ChatSummary?, val repoError: String?, val filesCopied: Int? = null, val filesSkipped: List<String> = emptyList(), val filesError: String? = null)
data class PlainChats(val project: Project?, val chats: List<ChatSummary>)
data class AgentsDraft(val agentsMd: String, val drafted: String, val version: String)
data class ModelSwitch(val chat: ChatSummary, val switched: Boolean, val handoff: Handoff?)

/** The projects routes (projects-api.md). Open so tests can stand in for the network. */
open class ProjectsApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    private val json = "application/json".toMediaType()
    private companion object { const val CLAUDE_SECONDS = 45 }

    private suspend fun call(method: String, vararg path: String, query: Map<String, String?> = emptyMap(), body: JsonObject? = null, timeoutSec: Int? = null): JsonObject {
        val cfg = server() ?: throw ProjectsException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw ProjectsException("Bad server address") }
            .newBuilder().apply { path.forEach { addPathSegment(it) }; query.forEach { (k, v) -> if (!v.isNullOrEmpty()) addQueryParameter(k, v) } }.build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}")
            .method(method, body?.toString()?.toRequestBody(json) ?: if (method == "GET") null else "{}".toRequestBody(json)).build()
        val client = if (timeoutSec == null) http else http.newBuilder().readTimeout(timeoutSec.toLong(), java.util.concurrent.TimeUnit.SECONDS).callTimeout((timeoutSec + 10).toLong(), java.util.concurrent.TimeUnit.SECONDS).build()
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(req).execute().use { r ->
                    val o = parseObject(r.body.string())
                    if (!r.isSuccessful) throw ProjectsException(o?.str("message")?.takeIf { it.isNotBlank() } ?: line(r.code), r.code, o?.str("error"), o)
                    o ?: JsonObject(emptyMap())
                }
            } catch (e: IOException) { throw ProjectsException("Can't reach the server. Check the connection and try again.") }
        }
    }

    private fun line(code: Int) = when (code) {
        400 -> "The server didn't accept that"; 401 -> "The token was refused. Sign in again in Settings."; 403 -> "That isn't allowed here"; 404 -> "That is no longer on the server"
        409 -> "That can't be done right now. Try again in a moment."; 413 -> "That's too big to save"; 502 -> "The other service didn't answer. Try again."; else -> "The server had a problem. Try again."
    }
    private fun bad(): Nothing = throw ProjectsException("Unexpected answer from the server. Update the server or try again.", 200)
    private fun modelJson(m: ModelRef) = buildJsonObject { put("provider", m.provider); put("modelId", m.modelId) }

    // ---- projects
    open suspend fun list(profile: String?, archived: Boolean = false): List<Project> =
        call("GET", "api", "projects", query = mapOf("profile" to profile, "archived" to if (archived) "1" else null)).arr("projects")?.mapNotNull { ProjectParse.project(it as? JsonObject) }.orEmpty()

    open suspend fun get(id: String): ProjectDetail = call("GET", "api", "projects", id).let { o ->
        ProjectDetail(ProjectParse.project(o.obj("project")) ?: bad(), o.arr("chats")?.mapNotNull { ChatParse.chat(it as? JsonObject) }.orEmpty(), ProjectParse.git(o.obj("git")))
    }

    private fun created(o: JsonObject) = CreatedProject(ProjectParse.project(o.obj("project")) ?: bad(), ChatParse.chat(o.obj("chat")), o.str("repoError"),
        o.obj("filesCopied")?.long("count")?.toInt(), o.obj("filesCopied")?.arr("skipped")?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty(), o.str("filesError"))
    open suspend fun createEmpty(profile: String?, name: String, agentsMd: String? = null): CreatedProject =
        created(call("POST", "api", "projects", body = buildJsonObject { profile?.let { put("profile", it) }; put("name", name); agentsMd?.let { put("agentsMd", it) } }))
    open suspend fun createFromRepo(profile: String?, source: String, fullName: String, name: String? = null): CreatedProject =
        created(call("POST", "api", "projects", body = buildJsonObject { profile?.let { put("profile", it) }; put("repo", buildJsonObject { put("source", source); put("fullName", fullName) }); name?.let { put("name", it) } }))
    open suspend fun createFromChat(profile: String?, name: String, agentsMd: String, chatId: String, createRepo: Boolean, copyFiles: Boolean = false): CreatedProject =
        created(call("POST", "api", "projects", body = buildJsonObject { profile?.let { put("profile", it) }; put("name", name); put("agentsMd", agentsMd); put("fromChat", chatId); put("createRepo", createRepo); if (copyFiles) put("copyFiles", true) }, timeoutSec = 90))
    /** Up to 30 s on the server: a model drafts the name and the first AGENTS.md. */
    open suspend fun draft(chatId: String): ProjectDraft = ProjectParse.draft(call("POST", "api", "chats", chatId, "project-draft", timeoutSec = 45))

    /** Start a failed download again. */
    open suspend fun cloneRetry(id: String): Project = ProjectParse.project(call("POST", "api", "projects", id, "clone", "retry").obj("project")) ?: bad()
    /** Remove a project whose download never finished. The server refuses for every other project: nothing finished is ever deleted. */
    open suspend fun remove(id: String) { call("DELETE", "api", "projects", id) }
    /** A first AGENTS.md written from what is in the repo. Nothing is saved. */
    open suspend fun agentsDraft(id: String): AgentsDraft = call("POST", "api", "projects", id, "agents-draft", timeoutSec = 45).let { AgentsDraft(it.str("agentsMd").orEmpty(), it.str("drafted") ?: "template", it.str("version") ?: "none") }
    /** Create the private GitHub repo for a project that has none. */
    open suspend fun createRepo(id: String): Project = ProjectParse.project(call("POST", "api", "projects", id, "repo", body = buildJsonObject { }, timeoutSec = 60).obj("project")) ?: bad()
    /** Accept exactly this command text, so the server may run it. */
    open suspend fun acceptChecks(id: String, kind: String, command: String): ProjectChecks = ProjectParse.checks(call("POST", "api", "projects", id, "checks", "accept", body = buildJsonObject { put("kind", kind); put("command", command) }))

    open suspend fun patch(id: String, name: String? = null, archived: Boolean? = null, model: ModelRef? = null): Project =
        ProjectParse.project(call("PATCH", "api", "projects", id, body = buildJsonObject { name?.let { put("name", it) }; archived?.let { put("archived", it) }; model?.let { put("model", modelJson(it)) } }).obj("project")) ?: bad()

    /** Auto ship on or off. On (and on again after a pause) carries [seen], the version of the release files the person was shown. */
    open suspend fun setAutoShip(id: String, on: Boolean, seen: String?): Project =
        ProjectParse.project(call("PATCH", "api", "projects", id, body = buildJsonObject { put("autoShip", on); if (on) seen?.let { put("releaseFiles", it) } }).obj("project")) ?: bad()

    /** Take every chat out of the project and archive it. No file is touched. */
    open suspend fun toChats(id: String): PlainChats = call("POST", "api", "projects", id, "to-chats", body = buildJsonObject { }).let { o ->
        PlainChats(ProjectParse.project(o.obj("project")), o.arr("chats")?.mapNotNull { ChatParse.chat(it as? JsonObject) }.orEmpty())
    }

    // ---- AGENTS.md
    open suspend fun agents(id: String): AgentsFile = ProjectParse.agents(call("GET", "api", "projects", id, "agents")) ?: bad()
    /** [baseVersion] is the version the text was read at ("none" to create). A `conflict` answer carries the server's text in `current`. */
    open suspend fun saveAgents(id: String, text: String, baseVersion: String): AgentsFile =
        ProjectParse.agents(call("PUT", "api", "projects", id, "agents", body = buildJsonObject { put("text", text); put("baseVersion", baseVersion) })) ?: bad()

    // ---- repos
    open suspend fun repos(profile: String, q: String = "", limit: Int = 30): RepoSearch = ProjectParse.repos(call("GET", "api", "profiles", profile, "repos", query = mapOf("q" to q, "limit" to limit.toString())))

    // ---- changes, checks
    open suspend fun changes(id: String, worktree: String? = null): ProjectChanges = ProjectParse.changes(call("GET", "api", "projects", id, "changes", query = mapOf("worktree" to worktree)))
    open suspend fun diff(id: String, path: String, worktree: String? = null, context: Int? = null): FileDiff = ProjectParse.diff(call("GET", "api", "projects", id, "diff", query = mapOf("path" to path, "worktree" to worktree, "context" to context?.toString())))
    open suspend fun checks(id: String): ProjectChecks = ProjectParse.checks(call("GET", "api", "projects", id, "checks"))
    open suspend fun runChecks(id: String) { call("POST", "api", "projects", id, "checks", "run") }

    // ---- tracker
    open suspend fun tracker(id: String): ProjectTracker = TrackerParse.tracker(call("GET", "api", "projects", id, "tracker").obj("tracker")) ?: bad()

    // ---- ship
    open suspend fun shipPlan(id: String, version: String? = null): ShipPlan = ProjectParse.plan(call("POST", "api", "projects", id, "ship", "plan", body = buildJsonObject { version?.let { put("version", it) } })) ?: bad()
    open suspend fun shipRun(id: String, planId: String): ShipRun = ProjectParse.ship(call("POST", "api", "projects", id, "ship", "run", body = buildJsonObject { put("planId", planId) }).obj("ship")) ?: bad()
    open suspend fun ship(id: String): ShipRun? = ProjectParse.ship(call("GET", "api", "projects", id, "ship").obj("ship"))
    open suspend fun shipStop(id: String): ShipRun? = ProjectParse.ship(call("POST", "api", "projects", id, "ship", "stop").obj("ship"))

    // ---- profile page
    open suspend fun access(profile: String, refresh: Boolean = false): ProfileAccess = ProjectParse.access(call("GET", "api", "profiles", profile, "access", query = mapOf("refresh" to if (refresh) "1" else null)))
    open suspend fun setProvider(profile: String, provider: String, enabled: Boolean): ProfileAccess =
        ProjectParse.access(call("PATCH", "api", "profiles", profile, "access", body = buildJsonObject { put("providers", buildJsonObject { put(provider, enabled) }) }))
    /** The profile's instructions with the version they were read at (null from a server that has none). */
    open suspend fun instructions(profile: String): Pair<String, String?> = call("GET", "api", "profiles", profile, "instructions").let { (it.str("text") ?: it.str("instructions").orEmpty()) to it.str("version") }
    open suspend fun saveInstructions(profile: String, text: String, baseVersion: String?): Pair<String, String?> =
        call("PUT", "api", "profiles", profile, "instructions", body = buildJsonObject { put("text", text); baseVersion?.let { put("baseVersion", it) } }).let { (it.str("text") ?: text) to it.str("version") }

    // ---- connectors of the Claude account (PROTOCOL.md "Connectors"). Asking Claude takes up to 25 s on the server.
    open suspend fun connectors(profile: String, refresh: Boolean = false): ConnectorList =
        ConnectorParse.list(call("GET", "api", "profiles", profile, "connectors", query = mapOf("refresh" to if (refresh) "1" else null), timeoutSec = CLAUDE_SECONDS))
    open suspend fun connector(profile: String, id: String): AccountConnector = one(call("GET", "api", "profiles", profile, "connectors", id, timeoutSec = CLAUDE_SECONDS))
    open suspend fun setConnector(profile: String, id: String, on: Boolean): ConnectorChange = change(profile, id) { put("on", on) }
    /** Takes the person's choice away: the profile's default counts again, now and later (`features.connectorDefault`). */
    open suspend fun followDefault(profile: String, id: String): ConnectorChange = change(profile, id) { put("followsDefault", true) }
    private suspend fun change(profile: String, id: String, what: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        call("PATCH", "api", "profiles", profile, "connectors", id, body = buildJsonObject(what)).let { ConnectorChange(one(it), it.str("applies") == "next_message") }
    /** The profile's default for connectors nobody switched by hand. Gives the whole list after it: several rows can have changed. */
    open suspend fun setNewConnectors(profile: String, on: Boolean): ConnectorList =
        ConnectorParse.list(call("PATCH", "api", "profiles", profile, "connectors", body = buildJsonObject { put("newConnectors", if (on) "on" else "off") }))
    /** The address to sign in at. It is not checked here: see ConnectorLogic.signInUrl. */
    open suspend fun connectorSignIn(profile: String, id: String): String? = call("POST", "api", "profiles", profile, "connectors", id, "sign-in", timeoutSec = CLAUDE_SECONDS).str("url")
    open suspend fun checkConnector(profile: String, id: String): Pair<AccountConnector, String?> =
        call("POST", "api", "profiles", profile, "connectors", id, "check", timeoutSec = CLAUDE_SECONDS).let { one(it) to it.str("message") }
    /** Let one tool run without a question, or ask again. */
    open suspend fun setAlways(profile: String, id: String, tool: String, allow: Boolean): AccountConnector =
        one(call("PUT", "api", "profiles", profile, "connectors", id, "always", body = buildJsonObject { put("tool", tool); put("allow", allow) }))
    /** Whether this profile's Claude chats use the account's connectors at all. The server keeps the switch of each connector. */
    open suspend fun useConnectors(profile: String, on: Boolean) { call("PATCH", "api", "profiles", profile, "access", body = buildJsonObject { put("accountConnectors", on) }) }
    private fun one(o: JsonObject) = ConnectorParse.connector(o.obj("connector")) ?: bad()

    // ---- the layout of Home (PROTOCOL.md "Home layout"). The answers go on as they are: LayoutLogic reads them.
    open suspend fun layout(profile: String): JsonObject = call("GET", "api", "profiles", profile, "layout")
    /** Back to a layout the server still keeps; 0 is the standard one. */
    open suspend fun restoreLayout(profile: String, rev: Long): JsonObject = call("POST", "api", "profiles", profile, "layout", "restore", body = buildJsonObject { put("rev", rev) })
    open suspend fun resetLayout(profile: String): JsonObject = call("POST", "api", "profiles", profile, "layout", "reset", body = buildJsonObject { })

    // ---- the cards of a project's page (PROTOCOL.md "Cards on a project's page"). LayoutLogic reads the answers.
    open suspend fun page(project: String): JsonObject = call("GET", "api", "projects", project, "page")
    /** Somebody has the page open now. */
    open suspend fun lookAtPage(project: String) { call("POST", "api", "projects", project, "page", "look", body = buildJsonObject { }) }
    /** Back to a page the server still keeps; 0 is the one without cards. */
    open suspend fun restorePage(project: String, rev: Long): JsonObject = call("POST", "api", "projects", project, "page", "restore", body = buildJsonObject { put("rev", rev) })

    // ---- live cards
    open suspend fun widgets(profile: String): List<dev.dickey.hearth.feature.live.LiveWidget> = dev.dickey.hearth.feature.live.LiveLogic.list(call("GET", "api", "profiles", profile, "widgets"))
    /** Somebody looks at them now. */
    open suspend fun look(profile: String) { call("POST", "api", "profiles", profile, "widgets", "look", body = buildJsonObject { }) }
    /** Reads one now; the answer comes after the reading, which may take 20 seconds. One that failed is an answer too. */
    open suspend fun refreshWidget(profile: String, id: String) { call("POST", "api", "profiles", profile, "widgets", id, "refresh", body = buildJsonObject { }, timeoutSec = 45) }
    open suspend fun switchWidget(profile: String, id: String, on: Boolean) { call("POST", "api", "profiles", profile, "widgets", id, "on", body = buildJsonObject { put("on", on) }) }
    /** For good, with its values and history. */
    open suspend fun deleteWidget(profile: String, id: String) { call("DELETE", "api", "profiles", profile, "widgets", id) }

    // ---- live cards in a chat (PROTOCOL.md "Live cards in a chat"). ChatCardsLogic reads the answers.
    open suspend fun chatCards(chat: String): JsonObject = call("GET", "api", "chats", chat, "cards")
    /** Somebody has the chat open now. */
    open suspend fun lookAtChat(chat: String) { call("POST", "api", "chats", chat, "cards", "look", body = buildJsonObject { }) }
    /** A copy of the card on Home or on the page of the chat's project ([place]: `home`, `page`). The answer comes after its first reading. */
    open suspend fun keepCard(chat: String, id: String, place: String): JsonObject = call("POST", "api", "chats", chat, "cards", id, "keep", body = buildJsonObject { put("place", place) }, timeoutSec = 45)

    // ---- per-chat model
    open suspend fun setChatModel(chatId: String, model: ModelRef): ModelSwitch = call("POST", "api", "chats", chatId, "model", body = modelJson(model)).let { o ->
        ModelSwitch(ChatParse.chat(o.obj("chat")) ?: bad(), o.bool("switched") == true, ProjectParse.handoff(o.obj("handoff")))
    }
    open suspend fun sessions(chatId: String): ChatSessions = ProjectParse.sessions(call("GET", "api", "chats", chatId, "sessions"))
}

package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Hearth Projects as the server writes them (projects-api.md). Everything here is read by hand from JSON: an unknown
 * field is ignored, a missing one takes a quiet default, and an unknown value of a status never becomes "passed" or "done".
 */

/** What the server can do, from `/api/server-info`'s `features`. All false = a server from before projects: none of this UI shows. */
data class ServerFeatures(
    val projects: Boolean = false, val perChatModel: Boolean = false, val profileAccess: Boolean = false, val ship: Boolean = false, val handoff: Boolean = false,
    /** False when the code is there but Claude Code project chats cannot run yet; [projectsReason] says why. */
    val projectsReady: Boolean = true, val projectsReason: String? = null,
    /** The Inbox calls exist (PROTOCOL.md "Inbox"). Without it no Inbox shows anywhere. */
    val inbox: Boolean = false,
    /** The server lists its speech to text models and a dictation may name one (PROTOCOL.md "Speech to text models"). */
    val voiceModels: Boolean = false,
    /** A project can be turned back into plain chats. */
    val projectToChats: Boolean = false,
    /** Shipping is agreed in the chat by words, and a project can ship by itself (PROTOCOL.md "Auto ship"). */
    val shipChat: Boolean = false,
    /** The connectors of the Claude account can be seen and switched per profile (PROTOCOL.md "Connectors"). */
    val connectors: Boolean = false,
    /** The agent can ask the person a question that waits (PROTOCOL.md "Questions"). */
    val questions: Boolean = false,
    /** A message can go into a chat over REST, with an id that makes it count once (PROTOCOL.md "Messages over REST"). */
    val chatMessages: Boolean = false,
    /** Any file can go with a message (PROTOCOL.md "Files on a message"), up to [fileMax] bytes each and [filesPerMessage] on one message. */
    val attachments: Boolean = false, val fileMax: Long = 50_000_000, val filesPerMessage: Int = 10,
    /** A finished recording can be sent to a provider's model (PROTOCOL.md "Speech to text models"). */
    val voiceTranscribe: Boolean = false,
    /** Things that happen once, at a time (PROTOCOL.md "Reminders"). */
    val reminders: Boolean = false,
    /** A message can be changed or tried again, and the chat goes on from there (PROTOCOL.md "Change a message"). */
    val again: Boolean = false,
    /** A question on the side that does not go into the chat (PROTOCOL.md "Side questions"). */
    val sideQuestions: Boolean = false,
    /** The assistant can lay out Home (PROTOCOL.md "Home layout"). */
    val layout: Boolean = false,
    /** A Claude Code chat can answer with a model of the person's own provider and go back (PROTOCOL.md "Own models in Claude chats"). */
    val claudeOwnModels: Boolean = false,
    /** Cards on Home that keep themselves up to date (PROTOCOL.md "Live cards"). */
    val widgets: Boolean = false,
    /** A project's page can have cards (PROTOCOL.md "Cards on a project's page"). */
    val projectCards: Boolean = false,
    /** Live cards inside an answer (PROTOCOL.md "Live cards in a chat"). */
    val chatCards: Boolean = false,
    /** One connector can go back to the profile's default (PROTOCOL.md "Connectors"). */
    val connectorDefault: Boolean = false,
    /** A project has a live kanban board of tasks and agents. */
    val projectTracker: Boolean = false,
) {
    companion object {
        val None = ServerFeatures()
        /** [info]: the whole answer, for the limits that stand beside the features. */
        fun of(o: JsonObject?, info: JsonObject? = null): ServerFeatures {
            o ?: return None
            val files = info?.obj("attachments")
            fun on(k: String) = (o.long(k) ?: 0L) > 0L
            return ServerFeatures(on("projects"), on("perChatModel"), on("profileAccess"), on("ship"), on("handoff"), o.bool("projectsReady") != false, o.str("projectsReason"), on("inbox"), on("voiceModels"), on("projectToChats"), on("shipChat"), on("connectors"), on("questions"), on("chatMessages"),
                on("attachments"), files?.long("maxBytes")?.takeIf { it > 0 } ?: 50_000_000, files?.long("perMessage")?.toInt()?.takeIf { it > 0 } ?: 10, on("voiceTranscribe"), on("reminders"), on("again"), on("sideQuestions"), on("layout"), on("claudeOwnModels"), on("widgets"), on("projectCards"), on("chatCards"), on("connectorDefault"), on("projectTracker"))
        }
    }
}

enum class ProjectState { Cloning, Working, NeedsYou, ReadyToShip, Idle;
    companion object { fun of(s: String?) = when (s) { "cloning" -> Cloning; "working" -> Working; "needs_you" -> NeedsYou; "ready_to_ship" -> ReadyToShip; else -> Idle } }
}

/** Checks. [Unknown] is its own answer and is never drawn as passed. */
enum class CheckStatus { Passed, Failed, Running, Unknown;
    companion object { fun of(s: String?) = when (s) { "passed" -> Passed; "failed" -> Failed; "running" -> Running; else -> Unknown } }
}

data class ProjectRepo(val source: String, val fullName: String, val private: Boolean, val url: String?, val defaultBranch: String?)
data class CloneState(val status: String, val stage: String?, val percent: Int?, val message: String?) { val failed get() = status == "failed" }
data class ChangeTotals(val files: Int = 0, val additions: Int = 0, val deletions: Int = 0, val untracked: Int = 0, val at: Long? = null)
data class CheckSummary(val status: CheckStatus = CheckStatus.Unknown, val source: String = "none", val summary: String? = null, val at: Long? = null)
data class Shipped(val version: String, val at: Long)
data class AgentsInfo(val exists: Boolean = false, val version: String = "none", val lines: Int = 0)

data class ShipStep(val n: Int, val title: String, val status: String, val startedAt: Long?, val finishedAt: Long?, val output: String, val command: String? = null,
    /** "command", or "wait" for the step that watches the release run. [files]: exactly what a "save the changes" step puts in. */
    val kind: String = "command", val files: List<String> = emptyList())

/**
 * The files that decide how a project ships. [version] names exactly the text they have now: it goes back with a yes, so a yes is
 * never to files the person did not see. [changed] are the ones that differ from the last yes, which is why auto ship is paused.
 */
data class ReleaseFiles(val version: String, val changed: List<String> = emptyList())

/** One ship run. [status]: running, done, failed, stopped, interrupted. Anything else is shown as its own word, never as done. */
data class ShipRun(
    val id: String, val planId: String?, val version: String?, val status: String, val startedAt: Long?, val finishedAt: Long?,
    val stopRequested: Boolean, val steps: List<ShipStep>, val message: String?,
    /** The short form a project carries: which run and how it stands, without its steps. */
    val brief: Boolean = false,
) {
    /** How many steps are over, whichever way. */
    val over get() = steps.count { it.finishedAt != null || it.status in setOf("done", "failed", "skipped") }

    /** The news of the short form [now] on what is held here in full: the steps stay. A run that ended never runs again. */
    fun told(now: ShipRun?): ShipRun? = when {
        now == null || !now.brief || brief || now.id != id -> now
        !running && now.running -> this
        else -> copy(status = now.status, version = now.version ?: version, finishedAt = now.finishedAt)
    }

    val running get() = status == "running"
    val done get() = status == "done"
}

data class Project(
    val id: String, val profile: String?, val name: String, val slug: String = "", val folder: String? = null, val folderLabel: String = "",
    val archived: Boolean = false, val createdAt: Long = 0L, val updatedAt: Long = 0L,
    val state: ProjectState = ProjectState.Idle, val stateSince: Long? = null, val stateDetail: String? = null,
    val lastWorkedAt: Long? = null, val lastChatId: String? = null, val chatCount: Int = 0, val model: ModelRef? = null,
    val repo: ProjectRepo? = null, val clone: CloneState? = null, val changes: ChangeTotals? = null, val checks: CheckSummary = CheckSummary(),
    val lastShipped: Shipped? = null, val ship: ShipRun? = null, val agents: AgentsInfo = AgentsInfo(),
    /** [releaseFiles] is null on a server without auto ship. */
    val autoShip: Boolean = false, val autoShipPaused: Boolean = false, val releaseFiles: ReleaseFiles? = null,
    /** The object as the server sent it, kept for the copy on disk. */
    val raw: JsonObject = JsonObject(emptyMap()),
)

data class GitWorktree(val path: String, val branch: String?, val head: String?, val detached: Boolean, val current: Boolean)
data class GitInfo(val isRepo: Boolean, val branch: String?, val detached: Boolean, val head: String?, val worktrees: List<GitWorktree>)

data class AgentsFile(val exists: Boolean, val text: String, val version: String, val lines: Int = 0, val bytes: Int = 0)

data class ProjectDraft(
    val name: String, val slug: String, val folderLabel: String, val agentsMd: String, val drafted: String,
    /** Files the chat made that could be copied into the project. [filesComplete] false: it also ran commands that may have made files the server cannot see. */
    val filesCount: Int = 0, val filesSkipped: List<String> = emptyList(), val filesComplete: Boolean = true, val filesFolder: String? = null,
    /** The chat wrote its own AGENTS.md here. It is not copied: the project has its own. */
    val filesAgents: String? = null,
)

data class RepoSource(val id: String, val name: String, val status: String, val account: String?, val message: String?)
data class RepoItem(val source: String, val fullName: String, val name: String, val private: Boolean, val updatedAt: Long?, val defaultBranch: String?, val description: String?, val projectId: String?)
data class RepoSearch(val sources: List<RepoSource>, val repos: List<RepoItem>)

data class ChangedFile(val path: String, val status: String, val additions: Int, val deletions: Int, val binary: Boolean, val oldPath: String?)
data class ChangeBase(val kind: String, val ref: String?, val commit: String?)
data class ProjectChanges(
    val isRepo: Boolean, val branch: String?, val detached: Boolean, val head: String?, val base: ChangeBase?, val files: List<ChangedFile>,
    val totals: ChangeTotals, val truncated: Boolean, val worktrees: List<GitWorktree>, val fingerprint: String?, val at: Long?, val message: String?,
)
data class FileDiff(val path: String, val status: String, val binary: Boolean, val truncated: Boolean, val diff: String, val additions: Int, val deletions: Int)

data class TestBuild(val status: String, val source: String?, val version: String?, val url: String?, val installUrl: String?, val message: String?, val command: String? = null, val accepted: Boolean? = null)
data class ProjectChecks(
    val status: CheckStatus, val source: String, val stale: Boolean, val summary: String?, val command: String?, val failures: List<String>, val output: String,
    val startedAt: Long?, val finishedAt: Long?, val fingerprint: String?, val url: String?, val lastStatus: CheckStatus?, val lastFinishedAt: Long?, val testBuild: TestBuild?,
    /** Why the status is unknown: not_set_up, not_accepted, stale, ci_not_seen, ci_no_run, not_run. */
    val reason: String? = null,
    /** For a command from AGENTS.md: whether the person has accepted exactly this text. The server never runs it before. */
    val accepted: Boolean? = null,
)

data class ShipBlocker(val code: String, val message: String)
data class ShipPlan(
    val planId: String, val canShip: Boolean, val blockers: List<ShipBlocker>, val version: String?, val versionSource: String?, val source: String?,
    val steps: List<ShipStep>, val fingerprint: String?, val checks: CheckSummary, val warnings: List<String>, val createdAt: Long?, val expiresAt: Long?,
    /** Steps an earlier, unfinished ship already did: title to why. */
    val alreadyDone: List<Pair<String, String>> = emptyList(),
)

data class LimitWindow(val usedPercent: Int?, val resetsAt: Long?, val exhausted: Boolean)
/** The Claude account's limits as last seen by a run: one state for the whole server. */
data class AccountLimits(val fiveHour: LimitWindow?, val weekly: LimitWindow?, val exhausted: String?, val at: Long?)
data class ProviderAccount(val shared: Boolean, val signedIn: Boolean, val expiresAt: Long?, val plan: String?, val limits: String?, val windows: AccountLimits? = null)
data class AccessProvider(
    val id: String, val name: String, val kind: String, val enabled: Boolean, val status: String, val message: String?, val modelCount: Int,
    val keyHint: String?, val account: ProviderAccount?, val signInHow: String?, val signInMessage: String?,
)
data class AccessLogin(val id: String, val name: String, val status: String, val account: String?, val usedFor: String?, val message: String?)
data class ProfileAccess(val profile: String, val providers: List<AccessProvider>, val logins: List<AccessLogin>, val defaultModel: ModelRef?, val defaultModelBlocked: Boolean,
    /** After a switch-off: how many chats of this profile were using each provider. */
    val chatsUsing: Map<String, Int> = emptyMap())

data class HandoffSide(val engine: String?, val provider: String?, val modelId: String?, val name: String?, val sessionId: String?)
data class HandoffItem(val kind: String, val label: String)
data class Handoff(
    val id: String, val at: Long, val pending: Boolean, val from: HandoffSide, val to: HandoffSide, val resumed: Boolean,
    val carried: List<HandoffItem>, val notCarried: List<HandoffItem>,
)
data class ChatSession(val sessionId: String, val engine: String?, val startedAt: Long?, val endedAt: Long?, val active: Boolean)
data class ChatSessions(val sessions: List<ChatSession>, val handoffs: List<Handoff>)

object ProjectParse {
    private fun JsonObject.int(k: String): Int? = long(k)?.toInt()
    private fun JsonObject.objs(k: String): List<JsonObject> = arr(k)?.mapNotNull { it as? JsonObject }.orEmpty()
    private fun JsonObject.strs(k: String): List<String> = arr(k)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }.orEmpty()
    fun model(o: JsonObject?): ModelRef? = o?.str("modelId")?.let { ModelRef(o.str("provider").orEmpty(), it) }

    fun project(o: JsonObject?): Project? {
        o ?: return null
        val id = o.str("id") ?: return null
        return Project(
            id = id, profile = o.str("profile"), name = o.str("name")?.takeIf { it.isNotBlank() } ?: "Project", slug = o.str("slug").orEmpty(), folder = o.str("folder"),
            folderLabel = o.str("folderLabel").orEmpty(), archived = o.bool("archived") == true, createdAt = o.long("createdAt") ?: 0L, updatedAt = o.long("updatedAt") ?: 0L,
            state = ProjectState.of(o.str("state")), stateSince = o.long("stateSince"), stateDetail = o.str("stateDetail"), lastWorkedAt = o.long("lastWorkedAt"),
            lastChatId = o.str("lastChatId"), chatCount = o.int("chatCount") ?: 0, model = model(o.obj("model")),
            repo = o.obj("repo")?.let { r -> r.str("fullName")?.let { ProjectRepo(r.str("source") ?: "other", it, r.bool("private") == true, r.str("url"), r.str("defaultBranch")) } },
            clone = o.obj("clone")?.let { c -> CloneState(c.str("status") ?: "cloning", c.str("stage"), c.int("percent")?.coerceIn(0, 100), c.str("message")) },
            changes = totals(o.obj("changes")), checks = checkSummary(o.obj("checks")),
            lastShipped = o.obj("lastShipped")?.let { s -> s.str("version")?.let { Shipped(it, s.long("at") ?: 0L) } },
            ship = ship(o.obj("ship")), agents = o.obj("agents")?.let { a -> AgentsInfo(a.bool("exists") == true, a.str("version") ?: "none", a.int("lines") ?: 0) } ?: AgentsInfo(),
            autoShip = o.bool("autoShip") == true, autoShipPaused = o.bool("autoShipPaused") == true, releaseFiles = releaseFiles(o.obj("releaseFiles")),
            raw = o,
        )
    }

    /** Without a version there is nothing a yes could be to. */
    fun releaseFiles(o: JsonObject?): ReleaseFiles? = o?.str("version")?.takeIf { it.isNotBlank() }?.let { ReleaseFiles(it, o.strs("changed")) }

    fun totals(o: JsonObject?): ChangeTotals? = o?.let { ChangeTotals(it.int("files") ?: 0, it.int("additions") ?: 0, it.int("deletions") ?: 0, it.int("untracked") ?: 0, it.long("at")) }
    fun checkSummary(o: JsonObject?): CheckSummary = o?.let { CheckSummary(CheckStatus.of(it.str("status")), it.str("source") ?: "none", it.str("summary")?.takeIf { s -> s.isNotBlank() }, it.long("at")) } ?: CheckSummary()

    fun step(o: JsonObject): ShipStep = ShipStep(o.int("n") ?: 0, o.str("title").orEmpty(), o.str("status") ?: "pending", o.long("startedAt"), o.long("finishedAt"), o.str("output").orEmpty(), o.str("command"), o.str("kind") ?: "command", o.strs("files"))
    fun ship(o: JsonObject?): ShipRun? {
        o ?: return null
        val id = o.str("id") ?: return null
        return ShipRun(id, o.str("planId"), o.str("version"), o.str("status") ?: "unknown", o.long("startedAt"), o.long("finishedAt"), o.bool("stopRequested") == true, o.objs("steps").map(::step), o.str("message"), brief = o["steps"] == null)
    }

    fun worktree(o: JsonObject) = GitWorktree(o.str("path").orEmpty(), o.str("branch"), o.str("head"), o.bool("detached") == true, o.bool("current") == true)
    fun git(o: JsonObject?): GitInfo? = o?.let { GitInfo(it.bool("isRepo") == true, it.str("branch"), it.bool("detached") == true, it.str("head"), it.objs("worktrees").map(::worktree)) }

    fun agents(o: JsonObject?): AgentsFile? = o?.let { AgentsFile(it.bool("exists") == true, it.str("text").orEmpty(), it.str("version") ?: "none", it.int("lines") ?: 0, it.int("bytes") ?: 0) }

    fun draft(o: JsonObject) = ProjectDraft(o.str("name").orEmpty(), o.str("slug").orEmpty(), o.str("folderLabel").orEmpty(), o.str("agentsMd").orEmpty(), o.str("drafted") ?: "template",
        o.obj("files")?.int("count") ?: 0, o.obj("files")?.strs("skipped").orEmpty(), o.obj("files")?.bool("complete") != false, o.obj("files")?.str("folder"), o.obj("files")?.str("agentsMd"))

    fun repos(o: JsonObject) = RepoSearch(
        o.objs("sources").mapNotNull { s -> s.str("id")?.let { RepoSource(it, s.str("name") ?: it, s.str("status") ?: "error", s.str("account"), s.str("message")) } },
        o.objs("repos").mapNotNull { r -> r.str("fullName")?.let { RepoItem(r.str("source") ?: "other", it, r.str("name") ?: it.substringAfterLast('/'), r.bool("private") == true, r.long("updatedAt"), r.str("defaultBranch"), r.str("description"), r.str("projectId")) } },
    )

    fun changes(o: JsonObject) = ProjectChanges(
        isRepo = o.bool("isRepo") != false, branch = o.str("branch"), detached = o.bool("detached") == true, head = o.str("head"),
        base = o.obj("base")?.let { ChangeBase(it.str("kind") ?: "none", it.str("ref"), it.str("commit")) },
        files = o.objs("files").mapNotNull { f -> f.str("path")?.let { ChangedFile(it, f.str("status") ?: "modified", f.int("additions") ?: 0, f.int("deletions") ?: 0, f.bool("binary") == true, f.str("oldPath")) } },
        totals = totals(o.obj("totals")) ?: ChangeTotals(), truncated = o.bool("truncated") == true, worktrees = o.objs("worktrees").map(::worktree),
        fingerprint = o.str("fingerprint"), at = o.long("at"), message = o.str("message"),
    )
    fun diff(o: JsonObject) = FileDiff(o.str("path").orEmpty(), o.str("status") ?: "modified", o.bool("binary") == true, o.bool("truncated") == true, o.str("diff").orEmpty(), o.int("additions") ?: 0, o.int("deletions") ?: 0)

    fun checks(o: JsonObject) = ProjectChecks(
        status = CheckStatus.of(o.str("status")), source = o.str("source") ?: "none", stale = o.bool("stale") == true, summary = o.str("summary")?.takeIf { it.isNotBlank() }, command = o.str("command"),
        failures = o.strs("failures"), output = o.str("output").orEmpty(), startedAt = o.long("startedAt"), finishedAt = o.long("finishedAt"), fingerprint = o.str("fingerprint"), url = o.str("url"),
        lastStatus = o.obj("last")?.str("status")?.let(CheckStatus::of), lastFinishedAt = o.obj("last")?.long("finishedAt"),
        testBuild = o.obj("testBuild")?.let { TestBuild(it.str("status") ?: "none", it.str("source"), it.str("version"), it.str("url"), it.str("installUrl"), it.str("message"), it.str("command"), it.bool("accepted")) },
        reason = o.str("reason"), accepted = o.bool("accepted"),
    )

    fun plan(o: JsonObject): ShipPlan? {
        val id = o.str("planId") ?: return null
        return ShipPlan(
            id, o.bool("canShip") == true, o.objs("blockers").map { ShipBlocker(it.str("code").orEmpty(), it.str("message") ?: "Something is in the way") }, o.str("version"), o.str("versionSource"), o.str("source"),
            o.objs("steps").map(::step), o.str("fingerprint"), checkSummary(o.obj("checks")), o.strs("warnings"), o.long("createdAt"), o.long("expiresAt"),
            o.objs("alreadyDone").map { it.str("title").orEmpty() to it.str("why").orEmpty() },
        )
    }

    fun access(o: JsonObject) = ProfileAccess(
        profile = o.str("profile").orEmpty(),
        providers = o.objs("providers").mapNotNull { p -> p.str("id")?.let { id ->
            val a = p.obj("account"); val s = p.obj("signIn")
            AccessProvider(id, p.str("name") ?: id, p.str("kind") ?: "custom", p.bool("enabled") == true, p.str("status") ?: "unavailable", p.str("message"), p.int("modelCount") ?: 0, p.str("keyHint"),
                a?.let { ProviderAccount(it.bool("shared") == true, it.bool("signedIn") == true, it.long("expiresAt"), it.str("plan"), limits(it), windows(it.obj("limits"))) }, s?.str("how"), s?.str("message"))
        } },
        logins = o.objs("logins").mapNotNull { l -> l.str("id")?.let { AccessLogin(it, l.str("name") ?: it, l.str("status") ?: "not_set", l.str("account"), l.str("usedFor"), l.str("message")) } },
        defaultModel = model(o.obj("defaultModel")), defaultModelBlocked = o.bool("defaultModelBlocked") == true,
        chatsUsing = o.obj("chatsUsing")?.let { u -> u.keys.mapNotNull { k -> u.int(k)?.let { k to it } }.toMap() }.orEmpty(),
    )
    private fun window(o: JsonObject?) = o?.let { LimitWindow(it.int("usedPercent")?.coerceIn(0, 100), it.long("resetsAt"), it.bool("exhausted") == true) }
    private fun windows(o: JsonObject?) = o?.let { AccountLimits(window(it.obj("fiveHour")), window(it.obj("weekly")), it.str("exhausted"), it.long("at")) }?.takeIf { it.fiveHour != null || it.weekly != null }
    /** `limits` is text when the server has a line for it; an object is not guessed at. */
    private fun limits(a: JsonObject): String? = a.str("limits") ?: a.obj("limits")?.str("message")

    private fun side(o: JsonObject?) = HandoffSide(o?.str("engine"), o?.str("provider"), o?.str("modelId"), o?.str("name"), o?.str("sessionId"))
    private fun items(o: JsonObject, k: String) = o.objs(k).mapNotNull { i -> i.str("label")?.let { HandoffItem(i.str("kind").orEmpty(), it) } }
    fun handoff(o: JsonObject?): Handoff? {
        o ?: return null
        val id = o.str("id") ?: return null
        return Handoff(id, o.long("at") ?: 0L, o.bool("pending") == true, side(o.obj("from")), side(o.obj("to")), o.bool("resumed") == true, items(o, "carried"), items(o, "notCarried"))
    }
    fun sessions(o: JsonObject) = ChatSessions(
        o.objs("sessions").mapNotNull { s -> s.str("sessionId")?.let { ChatSession(it, s.str("engine"), s.long("startedAt"), s.long("endedAt"), s.bool("active") == true) } },
        o.objs("handoffs").mapNotNull { handoff(it) },
    )
}

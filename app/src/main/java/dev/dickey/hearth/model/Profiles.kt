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

enum class ShellMode(val wire: String, val label: String) { Full("full", "Full"), Workspace("workspace", "Workspace only"), Off("off", "Off");
    companion object { fun from(s: String?) = entries.firstOrNull { it.wire == s } ?: Full } }

data class Permissions(val shell: ShellMode = ShellMode.Full, val files: Boolean = true, val devices: Boolean = true, val weather: Boolean = true, val web: Boolean = true)
data class Quiet(val from: String, val to: String) {
    /** From is included, to is not; 22:00 to 07:00 wraps past midnight; equal or unreadable times mean never. */
    fun contains(now: java.time.LocalTime): Boolean {
        val a = parse(from) ?: return false; val b = parse(to) ?: return false
        return when { a == b -> false; a < b -> now >= a && now < b; else -> now >= a || now < b }
    }
    private fun parse(s: String) = runCatching { java.time.LocalTime.parse(s.trim()) }.getOrNull()
}
data class ProfileNotifications(val enabled: Boolean = true, val quiet: Quiet? = null) {
    /** True when a "finished" or automation notice should stay silent at [now]: the profile has them off, or it is inside quiet hours. Approvals never ask this. */
    fun silentAt(now: java.time.LocalTime): Boolean = !enabled || quiet?.contains(now) == true
}
data class ModelRef(val provider: String, val modelId: String)

/** A profile as the server describes it (`hearth-19-contract.md`). Unknown fields are ignored; missing ones take the quiet default. */
data class Profile(
    val id: String, val name: String, val icon: String = "", val template: String = "custom", val archived: Boolean = false,
    val engine: String = "durable", val model: ModelRef? = null, val thinking: String? = null, val autocompactPercent: Int? = null,
    val permissions: Permissions = Permissions(), val knowledgeDirs: List<String> = emptyList(), val notifications: ProfileNotifications = ProfileNotifications(),
    val topicCount: Int = 0, val activeTopic: String? = null,
    /** 1.13: per capability (shell, files, devices, weather, web) off, ask or allow. Empty on a server older than 1.13. */
    val levels: Map<String, String> = emptyMap(),
    /** Ask before risky shell commands and writes outside the workspace. Null on a server that has no such switch. */
    val askRisky: Boolean? = null,
) {
    /** The percent the server compacts at; 80 when the profile leaves it to the default. */
    val autocompact get() = autocompactPercent ?: DEFAULT_AUTOCOMPACT

    companion object {
        const val DEFAULT_AUTOCOMPACT = 80
        fun of(o: JsonObject): Profile? {
            val id = o.str("id") ?: return null
            val p = o.obj("permissions")
            val n = o.obj("notifications")
            val q = n?.obj("quietHours")
            return Profile(
                id, o.str("name") ?: id, o.str("icon").orEmpty(), o.str("template") ?: "custom", o.bool("archived") == true,
                o.str("engine") ?: "durable", o.obj("model")?.let { m -> m.str("modelId")?.let { ModelRef(m.str("provider").orEmpty(), it) } },
                o.str("thinking"), o.long("autocompactPercent")?.toInt(),
                Permissions(ShellMode.from(p?.str("shell")), p?.bool("files") != false, p?.bool("devices") != false, p?.bool("weather") != false, p?.bool("web") != false),
                o.arr("knowledgeDirs")?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                ProfileNotifications(n?.bool("enabled") != false, q?.let { Quiet(it.str("from").orEmpty(), it.str("to").orEmpty()) }),
                o.long("topicCount")?.toInt() ?: 0, o.str("activeTopic"),
                o.obj("permissionLevels")?.let { l -> l.keys.mapNotNull { k -> l.str(k)?.let { k to it } }.toMap() }.orEmpty(),
                o.bool("askRisky"),
            )
        }
    }
}

data class ProfileList(val profiles: List<Profile>, val active: String?, val activeTopic: String?)
data class Topic(val sessionId: String, val startedAt: String?, val title: String?, val gone: Boolean = false, val entries: List<JsonObject> = emptyList())
data class TimelinePage(val topics: List<Topic>, val nextBefore: String?)
data class EngineInfo(val id: String, val name: String, val available: Boolean, val reason: String?)
data class ModelInfo(val id: String, val name: String, val provider: String, val contextWindow: Long?, val images: Boolean = false, val costIn: Double? = null, val costOut: Double? = null,
    /** The thinking levels this model supports, in order (1.13). Empty = the server did not say. */
    val thinkingLevels: List<String> = emptyList(), val reasoning: Boolean = false,
    /** 1.15, Claude Code (`/api/models?profile=`): true = a run on it worked, false = it failed with a model error ([reason] says why), null = not tried yet or an older server. */
    val available: Boolean? = null, val reason: String? = null,
    /** The full model id the alias ran as (e.g. claude-opus-5-5), when the server has seen one. */
    val resolvedModel: String? = null,
    /** A few words about the model ("Most capable"). */
    val description: String? = null,
    /** 1.28.1, Claude Code: the version this alias is right now ("Opus 5.6"), as the server read it from Claude Code. Null = not known. */
    val versionName: String? = null,
    /** 1.29 (`?allowed=1`): the engine that runs it, whether this profile may use it now, and why not ([reason] is the sentence). Null = the server did not say. */
    val engine: String? = null, val usable: Boolean? = null, val reasonCode: String? = null,
    /** A model of the person's own provider that can answer in a Claude Code chat: picking it there changes the model and nothing else. */
    val inClaudeChat: Boolean = false) {
    val ref get() = ModelRef(provider, id)
    /** Free when both prices are zero; unknown when neither is given. */
    val free get() = (costIn ?: costOut) != null && (costIn ?: 0.0) == 0.0 && (costOut ?: 0.0) == 0.0
}

/** A provider the server talks to (Settings › Providers). [status] is ok, no_key or error. The key itself is never sent to the phone, only [keyHint]. */
data class ProviderInfo(val id: String, val name: String, val configured: Boolean, val enabled: Boolean, val modelCount: Int, val status: String, val error: String?, val keyHint: String?,
    val baseUrl: String = "", val builtin: Boolean = true, val fetchedAt: String? = null)
data class ServerInfo(val version: String, val piVersion: String?, val profileCount: Int, val engines: List<EngineInfo>, val uptimeSeconds: Long?, val errors: List<String>,
    /** 1.29: what this server can do beyond chats (projects, per-chat models, ship). An older server sends none. */
    val features: ServerFeatures = ServerFeatures.None)

object ProfileParse {
    fun topic(o: JsonObject): Topic? = o.str("sessionId")?.let { Topic(it, o.str("startedAt"), o.str("title"), o.bool("gone") == true, o.arr("entries")?.mapNotNull { e -> e as? JsonObject }.orEmpty()) }
    fun engines(a: JsonArray?): List<EngineInfo> = a?.mapNotNull { (it as? JsonObject)?.let { o -> o.str("id")?.let { id -> EngineInfo(id, o.str("name") ?: id, o.bool("available") == true, o.str("reason")) } } }.orEmpty()
}

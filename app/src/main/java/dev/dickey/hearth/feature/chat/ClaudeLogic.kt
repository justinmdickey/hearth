package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.feature.profiles.ThinkingLevels
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.RateLimitInfo
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** 1.15: which models a profile's picker shows, and `/model <name>`. Pure. */
object ModelLogic {
    /**
     * The picker's list for a profile on [engine]. [forProfile] is the answer of `/api/models?profile=` (null until loaded);
     * an older server ignores the parameter and answers every model, so a Claude Code profile keeps only claude-code entries,
     * and falls back to the built-in four when there are none. A Hearth profile shows what the server gave, as before.
     */
    fun forProfile(engine: String?, forProfile: List<ModelInfo>?, all: List<ModelInfo>): List<ModelInfo> {
        if (engine == ProfileEngines.CLAUDE) return (forProfile ?: all).filter { it.provider == ProfileEngines.CLAUDE }.ifEmpty { ProfileEngines.CLAUDE_MODELS }
        return forProfile?.takeIf { it.isNotEmpty() } ?: all
    }

    /** The entry for [ref]: same provider and id, else the same id. */
    fun find(ref: ModelRef?, models: List<ModelInfo>): ModelInfo? = ref?.let { r -> models.firstOrNull { it.ref == r } ?: models.firstOrNull { it.id == r.modelId } }

    private val CLAUDE_ID = Regex("^claude-[a-z0-9.-]{3,60}(\\[1m])?$")

    /**
     * `/model <arg>`: an id or a name (any case), else the one model whose id or short name contains it. On Claude Code a full
     * `claude-…` id is passed on as typed (the server checks it). Null when nothing fits.
     */
    fun resolve(arg: String, models: List<ModelInfo>, engine: String?): ModelInfo? {
        val a = arg.trim().lowercase()
        if (a.isEmpty()) return null
        models.firstOrNull { it.id.lowercase() == a }?.let { return it }
        models.firstOrNull { it.name.lowercase() == a || ModelFormat.shortModelName(it.id, it.name)?.lowercase() == a }?.let { return it }
        val some = models.filter { a in it.id.lowercase() || ModelFormat.shortModelName(it.id, it.name)?.lowercase()?.contains(a) == true }
        if (some.size == 1) return some.first()
        if (engine == ProfileEngines.CLAUDE && CLAUDE_ID.matches(a)) return ModelInfo(a, a, ProfileEngines.CLAUDE, null)
        return null
    }
}

/** A Claude Code chat that answers with a model of the person's own provider. Pure. */
object OwnModelLogic {
    /** Under "Connectors" in the + menu while such a model is chosen. */
    const val CONNECTORS_OFF = "Off while this model answers"
    const val NO_EFFORT = "This model has no effort to set"

    /** [on]: the server can do it. The chat's [engine] is Claude Code and another provider's [model] is chosen. */
    fun answers(on: Boolean, engine: String?, model: ModelRef?): Boolean = on && engine == ProfileEngines.CLAUDE && model != null && model.provider != ProfileEngines.CLAUDE

    /** The engine a new chat will get, by the server's own rule. [listed]: the picked model as the server lists it; null = not known yet, then the profile's engine. */
    fun newChatEngine(on: Boolean, profileEngine: String?, listed: ModelInfo?): String? =
        if (on && profileEngine == ProfileEngines.CLAUDE && listed != null && listed.provider != ProfileEngines.CLAUDE && !listed.inClaudeChat) ProfileEngines.HEARTH else profileEngine

    /** The models a chat on [engine] can change to and stay what it is, for `/model`: [listed], and with it the own ones that may be used. */
    fun staying(on: Boolean, engine: String?, listed: List<ModelInfo>, allowed: List<ModelInfo>?): List<ModelInfo> =
        if (on && engine == ProfileEngines.CLAUDE) listed + allowed.orEmpty().filter { it.inClaudeChat && it.usable != false } else listed

    /**
     * Who wrote each answer: the last text of every turn, by its key. Empty until one of them came from an own model, so a chat
     * that only Claude answered looks as it always did.
     */
    fun authors(items: List<ChatItem>): Map<String, ModelRef> {
        if (items.none { it is AssistantItem && it.model != null && it.model.provider != ProfileEngines.CLAUDE }) return emptyMap()
        val out = LinkedHashMap<String, ModelRef>()
        var last: AssistantItem? = null
        fun close() { last?.let { a -> a.model?.let { out[a.key] = it } }; last = null }
        items.forEach { if (it is UserItem || it is CompactItem) close() else if (it is AssistantItem && it.text.isNotBlank()) last = it }
        close()
        return out
    }
}

/** 1.15: `/effort`, the thinking level of the chat's model. Pure. */
object EffortLogic {
    /** The Claude Code bridge's levels; never pi's off or minimal. */
    val CLAUDE_LEVELS = listOf("auto", "low", "medium", "high", "xhigh", "max")

    fun levels(model: ModelInfo?, engine: String?): List<String> = when {
        engine == ProfileEngines.CLAUDE || model?.provider == ProfileEngines.CLAUDE ->
            model?.thinkingLevels.orEmpty().filter { it != "off" && it != "minimal" }.ifEmpty { CLAUDE_LEVELS }
        else -> ThinkingLevels.of(model)
    }

    /**
     * A Claude Code profile's Thinking choices. "Server default" (no level) already means auto, so auto itself is not offered:
     * an older server would refuse `thinking: "auto"` on a profile.
     */
    fun profileLevels(model: ModelInfo?): List<String> = levels(model, ProfileEngines.CLAUDE).filter { it != "auto" }

    /** `/effort <arg>`: one of [levels], any case; null when it is none of them. */
    fun resolve(arg: String, levels: List<String>): String? = arg.trim().let { a -> levels.firstOrNull { it.equals(a, ignoreCase = true) } }

    fun label(level: String): String = when (level) { "xhigh" -> "Extra high"; else -> level.replaceFirstChar { it.uppercase() } }

    /** The one quiet line after a change. */
    fun doneLine(level: String): String = "Effort: " + label(level).lowercase()

    fun unknownLine(arg: String, levels: List<String>): String = "No effort called ${arg.trim().take(24)}; try " + levels.joinToString(", ")
}

/** 1.15: the plan-limit line above the composer. Pure. */
object RateLimitLogic {
    /**
     * Shown only while Claude warns or refuses; nothing at all otherwise. "Weekly limit 92% · resets Thu 9:00 AM". A warning whose
     * reset time has passed at [nowMs] is old news and hidden; without a reset time, one seen ([RateLimitInfo.at]) longer ago than
     * its window is too. A missing `at` (an older server) is fine.
     */
    fun line(r: RateLimitInfo?, zone: ZoneId = ZoneId.systemDefault(), nowMs: Long = System.currentTimeMillis()): String? {
        if (r == null || (r.status != "allowed_warning" && r.status != "rejected")) return null
        val (label, window) = when (r.rateLimitType) {
            "five_hour" -> "5-hour limit" to r.fiveHour
            "seven_day" -> "Weekly limit" to r.sevenDay
            "seven_day_opus" -> "Weekly Opus limit" to r.sevenDay
            "seven_day_sonnet" -> "Weekly Sonnet limit" to r.sevenDay
            else -> {
                // Unknown type: the fuller of the two windows.
                val five = r.fiveHour?.utilization ?: -1.0; val seven = r.sevenDay?.utilization ?: -1.0
                if (five < 0 && seven < 0) "Usage limit" to null else if (seven >= five) "Weekly limit" to r.sevenDay else "5-hour limit" to r.fiveHour
            }
        }
        val pct = (r.utilization ?: window?.utilization)?.let(::percent)
        val resets = r.resetsAt ?: window?.resetsAt
        if (resets != null && resets * 1000 <= nowMs) return null
        if (resets == null && r.at != null && nowMs - r.at > windowMs(r.rateLimitType)) return null
        val head = when { r.status == "rejected" -> "$label reached"; pct != null -> "$label $pct%"; else -> "$label almost reached" }
        return head + (resets?.let { " · resets " + resetTime(it, zone) } ?: "")
    }

    private fun windowMs(type: String?): Long = if (type?.startsWith("seven_day") == true) 7 * 24 * 3_600_000L else 5 * 3_600_000L

    /** 0..1 as a whole percent (a server that already sends 0..100 is read as is). */
    fun percent(u: Double): Int = (if (u <= 1.0) u * 100 else u).roundToInt().coerceIn(0, 100)

    private val FMT = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.US)
    fun resetTime(epochSeconds: Long, zone: ZoneId): String = FMT.format(Instant.ofEpochSecond(epochSeconds).atZone(zone))
}

object PanelLogic {
    /** A panel answer is shown only while its own sheet is still open: a late answer must not replace another panel or reopen a closed one. */
    fun accepts(open: ChatSheet?, name: String): Boolean = open == ChatSheet.Panel(name)
}

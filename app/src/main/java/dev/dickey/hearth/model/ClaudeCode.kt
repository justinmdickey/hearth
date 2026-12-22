package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.dbl
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 1.15 (Claude Code integration): one slash command from `GET /api/commands`. [name] has no slash. [run] and [target] say what the app does:
 * client new|compact, picker model|effort, panel context|usage|status, or prompt (sent as `/<name> <args>`). Parsed by hand, so no serializer is needed.
 */
data class CommandEntry(
    val name: String,
    val description: String = "",
    val argumentHint: String = "",
    /** hearth, claude, skill, command or plugin. */
    val source: String = "hearth",
    val run: String = "client",
    val target: String? = null,
    val aliases: List<String> = emptyList(),
) {
    val slash get() = "/$name"
}

/** The command list for one profile (and chat). [engine] is the server's word for the profile's engine, null when unknown. */
data class CommandCatalogue(val engine: String?, val commands: List<CommandEntry>)

/** A server-built sheet (`GET /api/panels/:name`): [text] is always there; [ui] is a `ui` block tree when the server could build one. */
data class Panel(val title: String, val text: String, val ui: JsonObject? = null)

/** One plan window of a Claude rate limit: [utilization] 0..1, [resetsAt] epoch seconds. */
data class RateWindow(val utilization: Double? = null, val resetsAt: Long? = null)

/** The latest Claude rate-limit state, normalised by the server (`claude_rate_limit` / stats `rateLimit`). [status] is allowed, allowed_warning or rejected. */
data class RateLimitInfo(
    val status: String,
    val rateLimitType: String? = null,
    val utilization: Double? = null,
    val resetsAt: Long? = null,
    val fiveHour: RateWindow? = null,
    val sevenDay: RateWindow? = null,
    val overageStatus: String? = null,
    val isUsingOverage: Boolean = false,
    /** When the server saw it (epoch ms); null from a server that does not say. */
    val at: Long? = null,
)

/** Lenient readers for the 1.15 shapes: anything missing takes its default; anything unreadable is dropped, never thrown. */
object ClaudeParse {
    private val NAME = Regex("^[a-z0-9][a-z0-9:_-]{0,63}$")

    /** Bidirectional overrides and marks: they can make text read differently from what it is. */
    private fun bidi(c: Char) = c.code in 0x202A..0x202E || c.code in 0x2066..0x2069 || c.code == 0x200E || c.code == 0x200F

    /** Control and bidi characters out, whitespace runs to one space, cut to [max] characters. Catalogue text can come from files a model wrote. */
    fun clean(s: String?, max: Int): String = s.orEmpty().filter { (!it.isISOControl() || it == ' ' || it == '\n' || it == '\t') && !bidi(it) }
        .replace(Regex("\\s+"), " ").trim().let { if (it.length > max) it.take(max - 1).trimEnd() + "…" else it }

    fun command(o: JsonObject): CommandEntry? {
        val name = o.str("name")?.trim()?.removePrefix("/")?.lowercase()?.takeIf { NAME.matches(it) } ?: return null
        return CommandEntry(
            name = name,
            description = clean(o.str("description"), 120),
            argumentHint = clean(o.str("argumentHint"), 40),
            source = o.str("source")?.lowercase() ?: "hearth",
            run = o.str("run")?.lowercase() ?: "",
            target = o.str("target")?.lowercase(),
            aliases = o.arr("aliases")?.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.removePrefix("/")?.lowercase()?.takeIf { a -> NAME.matches(a) } }.orEmpty(),
        )
    }

    fun catalogue(o: JsonObject): CommandCatalogue =
        CommandCatalogue(o.str("engine"), o.arr("commands")?.mapNotNull { (it as? JsonObject)?.let(::command) }.orEmpty().distinctBy { it.name })

    fun panel(o: JsonObject, fallbackTitle: String): Panel =
        Panel(o.str("title")?.takeIf { it.isNotBlank() } ?: fallbackTitle, o.str("text").orEmpty().take(2000), o.obj("ui"))

    private fun window(o: JsonObject?): RateWindow? = o?.let { RateWindow(it.dbl("utilization"), it.long("resetsAt") ?: it.dbl("resetsAt")?.toLong()) }

    fun rateLimit(o: JsonObject?): RateLimitInfo? {
        val status = o?.str("status") ?: return null
        return RateLimitInfo(
            status, o.str("rateLimitType"), o.dbl("utilization"), o.long("resetsAt") ?: o.dbl("resetsAt")?.toLong(),
            window(o.obj("fiveHour")), window(o.obj("sevenDay")), o.str("overageStatus"), o.bool("isUsingOverage") == true,
            o.long("at") ?: o.dbl("at")?.toLong(),
        )
    }
}

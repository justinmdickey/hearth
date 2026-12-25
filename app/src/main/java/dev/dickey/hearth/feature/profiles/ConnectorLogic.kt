package dev.dickey.hearth.feature.profiles

import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.ConnectorAsk
import dev.dickey.hearth.model.ConnectorList
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.model.ConnectorTool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What an empty Connectors page offers. */
enum class ConnectorFix(val label: String) { TurnOn("Turn on"), Claude("Open Claude"), Retry("Try again") }

/** The tools of one connector as its page groups them, each in the server's order. A tool is in one group only, and stays there when its permission changes. */
data class ConnectorTools(val asks: List<ConnectorTool>, val runs: List<ConnectorTool>)

/** Everything the connector pages and the connector approvals decide, without a screen. */
object ConnectorLogic {
    const val NOT_OPENED = "That sign-in link isn\u2019t on claude.ai, so it wasn\u2019t opened."
    const val NO_BROWSER = "No browser on this phone could open the sign-in page."
    const val OFFLINE = "Offline. This is the last list."
    const val NONE = "No connectors. Add them on claude.ai."
    const val NEXT_MESSAGE = "On from the next message"
    const val NEW_SAYS = "The default for those not set here"
    const val SET_HERE = "Set here"
    const val FOLLOWS = "Follows the default"
    const val FOLLOW = "Follow the default"
    const val ADMIN = "Only its admin can change that, on claude.ai."
    const val ASK = "Ask"
    const val ALWAYS = "Always allow"
    const val ALWAYS_ASKS = "Can delete or overwrite. Always asks."
    fun only(profile: String) = "For $profile in Hearth only"
    /** The permission can be chosen, or taken back. */
    fun chooses(t: ConnectorTool) = !t.destructive && (t.canAlways || t.always)
    const val DELETES = "This can delete or overwrite things"
    /** Ask Claude again by itself when what the server knows is older than this. */
    private const val OLD_MS = 10 * 60_000L
    private val HOSTS = setOf("claude.ai", "claude.com")

    /** The state in a word or two, and whether it needs the person. */
    fun state(c: AccountConnector, on: Boolean): Pair<String, Tone> = when {
        blocked(c) -> "Blocked by your organization" to Tone.Quiet
        !on -> "Off" to Tone.Quiet
        c.state == ConnectorState.Ready -> "Ready" to Tone.Quiet
        c.state == ConnectorState.NeedsSignIn -> "Needs a sign-in" to Tone.Act
        c.state == ConnectorState.Connecting -> "Connecting" to Tone.Quiet
        c.state == ConnectorState.NotAnswering -> "Not answering" to Tone.Act
        // Just switched on: how it is comes with the server's answer.
        c.state == ConnectorState.Off -> "Checking" to Tone.Quiet
        else -> "Not known" to Tone.Quiet
    }

    fun row(c: AccountConnector, on: Boolean, profile: String, canSwitch: Boolean): AccessRow {
        val (word, tone) = state(c, on)
        val line = if (c.followsDefault == false) "$word \u00b7 $SET_HERE" else word
        val name = name(c.name)
        return AccessRow(c.id, name, line, tone, on, canSwitch && maySwitch(c, on), "$name. $line. Opens details.", "Use $name in $profile")
    }

    /** The organization doesn't allow it; the server says so while it is off too. */
    fun blocked(c: AccountConnector) = c.blocked || c.state == ConnectorState.Blocked
    /** One that is blocked can be switched off, never on: that would not help. */
    fun maySwitch(c: AccountConnector, on: Boolean) = on || !blocked(c)
    /** What stands under the state on its page. A button that says the same makes it unneeded. */
    fun why(c: AccountConnector): String? = if (blocked(c)) ADMIN else c.message.takeIf { c.state != ConnectorState.NeedsSignIn || !c.canSignIn }
    /** Where its switch comes from, or null when the server did not say. */
    fun whose(c: AccountConnector): String? = c.followsDefault?.let { if (it) FOLLOWS else SET_HERE }
    fun defaultIs(on: Boolean) = "The default is " + if (on) "on" else "off"

    /** Waits for a sign-in, also while it is off: the server hides the state then, but still says that one can be started. */
    fun waits(c: AccountConnector) = !blocked(c) && (c.state == ConnectorState.NeedsSignIn || !c.on && c.canSignIn)
    fun waiting(n: Int) = if (n == 1) "1 needs a sign-in" else "$n need a sign-in"

    /** The server's order. Rows keep the places they had in [order] while the page is open, so none moves under the finger; new ones go last. */
    fun placed(l: List<AccountConnector>, order: List<String>): List<AccountConnector> =
        l.withIndex().sortedWith(compareBy({ order.indexOf(key(it.value)).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { it.index })).map { it.value }
    /** Two connectors can share an id (names that differ only in signs), never an id and a name. */
    fun key(c: AccountConnector) = c.id + "\n" + c.name

    /** Only what the server says runs without a question is under "Runs by itself". */
    fun groups(tools: List<ConnectorTool>): ConnectorTools {
        val (runs, asks) = tools.partition { !it.always && it.readOnly && !it.destructive && !it.asks }
        return ConnectorTools(asks, runs)
    }

    /** A name for a screen: one line, nothing hidden in it. */
    fun name(s: String): String = ApprovalText.visible(s.replace('\n', ' ').replace('\t', ' ')).trim()

    /** "send_message", "send-message" and "sendMessage" in words: "send message". */
    fun words(tool: String): String {
        val w = tool.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ").split('_', '-', ' ').filter { it.isNotEmpty() }
            .joinToString(" ") { p -> if (p.length > 1 && p.all { it.isUpperCase() || it.isDigit() }) p else p.lowercase() }
        return name(w.ifBlank { tool })
    }
    /** The line of a tool in a list: in words, or as it is when two of [all] would read the same. */
    fun toolLine(t: ConnectorTool, all: List<ConnectorTool>): String {
        val w = words(t.name)
        return if (all.count { words(it.name) == w } > 1) name(t.name) else w.replaceFirstChar { it.uppercase() }
    }

    /** The line and the button of a page with no list. */
    fun empty(l: ConnectorList): Pair<String, ConnectorFix> = when {
        l.available -> NONE to ConnectorFix.Retry
        l.reason == "account_connectors_off" -> "Claude connectors are off in this profile." to ConnectorFix.TurnOn
        // The Claude page of the profile has the switch, and says how to sign in.
        l.reason == "claude_off" -> (l.message ?: "Claude is off in this profile.") to ConnectorFix.Claude
        l.reason == "not_signed_in" -> (l.message ?: "Claude isn\u2019t signed in on the server.") to ConnectorFix.Claude
        else -> (l.message ?: "Connectors can\u2019t be used here right now.") to ConnectorFix.Retry
    }

    fun old(l: ConnectorList, now: Long): Boolean = l.available && !l.checking && (l.checkedAt == null || now - l.checkedAt > OLD_MS)

    /** The address to open for [url], or null when it is anything but a plain https link on claude.ai or claude.com. */
    fun signInUrl(url: String?): String? {
        if (url == null || url.any { it.code <= 0x20 || it.code > 0x7e || it == '\\' }) return null
        val u = url.toHttpUrlOrNull() ?: return null
        return if (u.isHttps && u.port == 443 && u.host in HOSTS && u.username.isEmpty() && u.password.isEmpty()) u.toString() else null
    }

    fun failed(what: String, offline: Boolean, message: String?) = if (offline) "$what: no connection." else message?.takeIf { it.isNotBlank() } ?: "$what. Try again."

    // ---- the question

    /** "Example Mail: send message", or null when the server did not say both. */
    fun askTitle(a: ConnectorAsk): String? = if (a.whole) name(a.name) + ": " + words(a.tool) else null
    /** After "Always allowed": the tool alone. */
    fun alwaysSaid(a: ConnectorAsk) = "Always allowed: " + words(a.tool)
    /** The words name the connector and the tool themselves, so a row that shows all of them hides nothing about who asks. */
    fun namesItself(detail: String): Boolean = detail.lineSequence().take(2).toList().let { it.size == 2 && it[0].startsWith("Connector: ") && it[1].startsWith("Tool: ") }
}

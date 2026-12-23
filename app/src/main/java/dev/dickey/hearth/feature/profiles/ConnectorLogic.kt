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
enum class ConnectorFix(val label: String) { TurnOn("Turn on"), Retry("Try again") }

/** The tools of one connector as its page groups them. A tool is in one group only. */
data class ConnectorTools(val always: List<ConnectorTool>, val asks: List<ConnectorTool>, val runs: List<ConnectorTool>)

/** Everything the connector pages and the connector approvals decide, without a screen. */
object ConnectorLogic {
    const val NOT_OPENED = "That sign-in link isn\u2019t on claude.ai, so it wasn\u2019t opened."
    const val NO_BROWSER = "No browser on this phone could open the sign-in page."
    const val OFFLINE = "Offline. This is the last list."
    const val NONE = "No connectors. Add them on claude.ai."
    const val NEXT_MESSAGE = "On from the next message"
    const val DELETES = "This can delete or overwrite things"
    /** Ask Claude again by itself when what the server knows is older than this. */
    private const val OLD_MS = 10 * 60_000L
    private val HOSTS = setOf("claude.ai", "claude.com")

    fun state(c: AccountConnector, on: Boolean): Pair<String, Tone> = "" to Tone.Quiet
    fun sorted(l: List<AccountConnector>): List<AccountConnector> = l
    fun placed(l: List<AccountConnector>, order: List<String>): List<AccountConnector> = l
    fun key(c: AccountConnector) = c.id
    fun groups(tools: List<ConnectorTool>): ConnectorTools = ConnectorTools(emptyList(), emptyList(), tools)
    fun words(tool: String): String = tool
    fun toolLine(t: ConnectorTool, all: List<ConnectorTool>): String = t.name
    fun empty(l: ConnectorList): Pair<String, ConnectorFix> = "" to ConnectorFix.Retry
    fun old(l: ConnectorList, now: Long): Boolean = false
    fun signInUrl(url: String?): String? = url
    fun askTitle(a: ConnectorAsk): String? = null
}

package dev.dickey.hearth.feature.home

import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.live.Live
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A shortcut on Home: its [prompt] goes in the message box, and is never sent by itself. */
data class HomeAction(val label: String, val prompt: String)

sealed interface HomeSection {
    data class Actions(val items: List<HomeAction>) : HomeSection
    /** What the assistant wrote: text and figures only, nothing in it can be tapped. */
    data class Card(val id: String, val title: String, val ui: UiBlock, /** It keeps itself up to date; [ui] is without the server's line about that. */ val live: Live? = null) : HomeSection
    data class Inbox(val limit: Int) : HomeSection
    data class Projects(val limit: Int) : HomeSection
    data class Chats(val limit: Int) : HomeSection
}

/** What can be moved in the side menu. Search, the profile, the Inbox and Settings are not among them: they stand where they always do. */
enum class MenuPart(val label: String) { Projects("Projects"), Chats("Chats"), Files("Files"), Brain("Brain"), Controls("Controls") }

/** The side menu as the assistant arranged it: [order] first, the rest after it as always. [hidden] never holds Controls. */
data class MenuLayout(val order: List<MenuPart>, val hidden: Set<MenuPart>)

/** One layout as this app can draw it. [sections] may be empty: then Home is the standard one, and the layout sets the menu or colors. */
data class HomeLayout(val theme: ThemeChoice?, val accent: AccentChoice?, val sections: List<HomeSection>, val menu: MenuLayout? = null)

/** What the assistant's tool says it did, for the card in the chat: a change of Home, or of the page of [project]. */
data class LayoutChange(val profile: String, val rev: Long, val previous: Long, val note: String, val project: String? = null)

/**
 * Reads the layout document of a server (PROTOCOL.md "Home layout"). Nothing in it can stop the app: a part that is unknown or wrong is
 * left out, and null means that nothing at all can be made of it.
 */
object LayoutLogic {
    private const val MAX_SECTIONS = 8; private const val MAX_CARDS = 4; private const val MAX_ACTIONS = 6; private const val MAX_LABEL = 24; private const val MAX_PROMPT = 500; private const val MAX_TITLE = 40
    private const val MAX_DEPTH = 6; private const val MAX_CHARS = 12_000
    private val nodes = setOf("text", "stat", "meter", "pairs", "list", "tags", "table", "chart", "timeline", "stack", "grid")

    const val CHANGED = "Layout changed"
    const val PAGE_CHANGED = "Project page changed"
    const val PAGE_AS_BEFORE = "The page is as it was before"
    /** On a project's page without cards. */
    const val ASK_FOR_CARD = "Ask in a chat here for a card on this page."
    const val BROKEN = "Your custom home couldn\u2019t be shown. This is the standard one."
    const val BROKEN_NEW = "The newest home couldn\u2019t be shown. This is the one before."
    const val AS_BEFORE = "The layout is as it was before"
    const val BY_HEARTH = "Written by Hearth"
    const val RESET = "Back to the standard layout"
    const val WAS_RESET = "The standard layout is back"

    const val HIDDEN = "Hidden in the menu"

    fun read(doc: JsonObject?): HomeLayout? = try { doc?.let(::parse) } catch (_: Exception) { null } catch (_: StackOverflowError) { null }

    private fun parse(doc: JsonObject): HomeLayout? {
        if (doc.long("v") != 1L) return null
        val theme = when (doc.str("theme")) { "system" -> ThemeChoice.System; "light" -> ThemeChoice.Light; "dark" -> ThemeChoice.Dark; else -> null }
        val accent = doc.str("accent")?.let { name -> AccentChoice.entries.firstOrNull { it.name.lowercase() == name } }
        val seen = HashSet<String>()
        var cards = 0
        val menu = menu(doc.obj("menu"))
        // Without a home the layout is about the rest: the menu and the colors.
        var understood = menu != null || "home" !in doc && (theme != null || accent != null)
        val sections = doc.arr("home").orEmpty().take(MAX_SECTIONS).mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val type = o.str("type") ?: return@mapNotNull null
            if (!seen.add(if (type == "card") "card/" + o.str("id") else type)) return@mapNotNull null
            when (type) {
                // Known, with nothing to draw in this version.
                "apps" -> { understood = true; null }
                "actions" -> { understood = true; actions(o).takeIf { it.isNotEmpty() }?.let { HomeSection.Actions(it) } }
                "card" -> if (++cards > MAX_CARDS) null else card(o)?.also { understood = true }
                "inbox" -> HomeSection.Inbox(limit(o)); "projects" -> HomeSection.Projects(limit(o)); "chats" -> HomeSection.Chats(limit(o))
                else -> null
            }
        }
        if (sections.isEmpty() && !understood) return null
        return HomeLayout(theme, accent, sections, menu)
    }

    /** The cards of a project's page, as many as there are. */
    fun cards(page: JsonObject?): List<HomeSection.Card> = try {
        page?.takeIf { it.long("v") == 1L }?.arr("cards").orEmpty().mapNotNull { e -> (e as? JsonObject)?.takeIf { it.str("type") == "card" }?.let(::card) }.distinctBy { it.id }
    } catch (_: Exception) { emptyList() } catch (_: StackOverflowError) { emptyList() }

    /** The menu of a layout, without the names this version does not know. Null = nothing in it changes anything. */
    private fun menu(o: JsonObject?): MenuLayout? {
        fun parts(key: String) = o?.arr(key).orEmpty().mapNotNull { e -> (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { n -> MenuPart.entries.firstOrNull { it.name.lowercase() == n } } }.distinct()
        val m = MenuLayout(parts("order"), parts("hidden").toSet() - MenuPart.Controls)
        return m.takeIf { it.order.isNotEmpty() || it.hidden.isNotEmpty() }
    }

    /** The parts of the menu from top to bottom, of those that are [there] in their standard order. */
    fun menuOrder(menu: MenuLayout, there: List<MenuPart>): List<MenuPart> = (menu.order.filter { it in there } + (there - menu.order.toSet())) - menu.hidden

    private fun limit(o: JsonObject): Int = (o.long("limit") ?: 5L).coerceIn(1L, 10L).toInt()

    private fun text(o: JsonObject, key: String, max: Int): String? = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::line)?.takeIf { it.isNotEmpty() }?.let { cut(it, max) }
    /** One line without anything that cannot be seen. The server sends nothing else; an older or a wrong one might. */
    private fun line(s: String): String = s.filterNot { it.isISOControl() && !it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }.replace(Regex("\\s+"), " ").trim()
    private fun cut(s: String, max: Int) = if (s.length <= max) s else s.substring(0, if (s[max - 1].isHighSurrogate()) max - 1 else max)

    private fun actions(o: JsonObject): List<HomeAction> = o.arr("items").orEmpty().take(MAX_ACTIONS).mapNotNull { e ->
        val a = e as? JsonObject ?: return@mapNotNull null
        // An app's shortcut opens an app, and there are none here.
        if (a.str("app") != null) return@mapNotNull null
        HomeAction(text(a, "label", MAX_LABEL) ?: return@mapNotNull null, text(a, "prompt", MAX_PROMPT) ?: return@mapNotNull null)
    }

    /** One card of Home, of a project's page or of a chat. */
    internal fun card(o: JsonObject): HomeSection.Card? {
        val id = o.str("id")?.takeIf { it.isNotEmpty() } ?: return null
        val whole = o["ui"] as? JsonObject ?: return null
        val title = text(o, "title", MAX_TITLE).orEmpty()
        // A live card is its block and a line for apps that do not know `live`. Anything else is drawn as it came, that line too.
        val block = whole.arr("children")?.takeIf { whole.str("type") == "stack" && it.size == 2 }?.first() as? JsonObject
        val live = LiveLogic.live(o["live"] as? JsonObject)
        if (live != null && block != null) drawn(block, 2)?.let { return HomeSection.Card(id, title, it, live) }
        return HomeSection.Card(id, title, drawn(whole, 1) ?: return null)
    }
    private fun drawn(o: JsonObject, depth: Int): UiBlock? = node(o, depth)?.toString()?.takeIf { it.length <= MAX_CHARS * 2 }?.let { Ui18.parse("", it) }

    /** [o] without the nodes a card may not have: one that could be tapped, load a picture or open something never gets in. */
    private fun node(o: JsonObject, depth: Int): JsonObject? {
        val type = o.str("type") ?: return null
        if (type !in nodes || depth > MAX_DEPTH) return null
        val kids = o["children"] as? JsonArray
        if (type == "stack" || type == "grid") {
            val keep = kids.orEmpty().mapNotNull { k -> (k as? JsonObject)?.let { node(it, depth + 1) } }
            return if (keep.isEmpty()) null else JsonObject(o + ("children" to JsonArray(keep)))
        }
        // An empty cell of a table is null here and nothing in the drawing.
        if (type == "table") (o["rows"] as? JsonArray)?.let { rows ->
            return JsonObject(o + ("rows" to JsonArray(rows.map { r -> (r as? JsonArray)?.let { JsonArray(it.map(::cell)) } ?: r })))
        }
        return o
    }
    private fun cell(e: JsonElement): JsonElement = when {
        e is JsonNull -> JsonPrimitive("")
        e is JsonPrimitive && !e.isString && e.content == "true" -> JsonPrimitive("Yes")
        e is JsonPrimitive && !e.isString && e.content == "false" -> JsonPrimitive("No")
        else -> e
    }

    /** `details` of the layout tool's result. Only a whole new layout gets a card with Undo: new figures on a card do not. */
    fun change(details: JsonObject?): LayoutChange? {
        details ?: return null
        val kind = details.str("kind")
        if (kind != "layout" && kind != "page" || details.str("action") != "set") return null
        val project = if (kind == "page") details.str("projectId") ?: return null else null
        return LayoutChange(details.str("profile") ?: return null, details.long("rev") ?: return null, details.long("previous") ?: return null, text(details, "note", 200).orEmpty(), project)
    }

    /** The chats of Home: the ones that are in no project, latest first. */
    fun recent(chats: List<ChatSummary>): List<ChatSummary> = chats.filter { it.projectId == null && it.kind == ChatKind.Chat && it.deletedAt == null }.sortedByDescending { it.lastAt }

    /** What a tapped shortcut leaves in the message box: its text, under what was typed already. */
    fun put(typed: String, prompt: String): String = if (typed.trim() == prompt.trim()) prompt else dev.dickey.hearth.feature.share.ShareLogic.under(typed, prompt)
}

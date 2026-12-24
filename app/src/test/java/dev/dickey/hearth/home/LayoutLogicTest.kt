package dev.dickey.hearth.home

import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UiNode
import dev.dickey.hearth.feature.home.HomeAction
import dev.dickey.hearth.feature.home.HomeSection
import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.home.MenuLayout
import dev.dickey.hearth.feature.home.MenuPart
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a layout of Home says, and what is left of one that is wrong. Invented data. */
class LayoutLogicTest {
    private fun read(s: String) = LayoutLogic.read(parseObject(s)!!)
    private fun home(vararg s: String) = read("""{"v":1,"home":[${s.joinToString(",")}]}""")
    private fun card(ui: String, id: String = "a") = """{"type":"card","id":"$id","title":"Water","ui":$ui}"""
    private fun types(n: UiNode): List<String> = listOf(n.type) + n.kids.flatMap(::types)
    private fun texts(n: UiNode): List<String> = listOfNotNull(n.s("text")) + n.kids.flatMap(::texts)

    @Test fun `a whole layout is read in its order`() {
        val l = read("""{"v":1,"theme":"light","accent":"teal","home":[
            {"type":"actions","items":[{"label":"Plan my day","prompt":"Plan my day, please"},{"label":"Board","app":"app_1"}]},{"type":"apps"},
            ${card("""{"type":"stat","label":"Fern","value":41,"unit":"%"}""")},{"type":"inbox","limit":3},{"type":"projects","limit":4},{"type":"chats"}]}""")!!
        assertEquals(ThemeChoice.Light, l.theme); assertEquals(AccentChoice.Teal, l.accent)
        assertEquals(HomeSection.Actions(listOf(HomeAction("Plan my day", "Plan my day, please"))), l.sections[0])
        assertEquals("Water", (l.sections[1] as HomeSection.Card).title)
        assertEquals(listOf(HomeSection.Inbox(3), HomeSection.Projects(4), HomeSection.Chats(5)), l.sections.drop(2))
    }

    @Test fun `every accent of the contract is one of ours`() {
        for (a in listOf("gold", "orange", "red", "pink", "purple", "blue", "teal", "green")) assertEquals(a, read("""{"v":1,"accent":"$a","home":[{"type":"chats"}]}""")!!.accent!!.name.lowercase())
        val l = read("""{"v":1,"accent":"mauve","theme":"sepia","home":[{"type":"chats"}]}""")!!
        assertNull(l.accent); assertNull(l.theme)
    }

    @Test fun `what is not known is left out, and a layout with nothing left is none`() {
        assertEquals(listOf(HomeSection.Chats(2)), home("""{"type":"weather"}""", "7", "null", """{"limit":3}""", """{"type":"chats","limit":2}""")!!.sections)
        for (bad in listOf("""{"v":2,"home":[{"type":"chats"}]}""", """{"home":[{"type":"chats"}]}""", """{"v":1}""", """{"v":1,"home":{}}""", """{"v":1,"home":[]}""", """{"v":1,"accent":"teal","home":[{"type":"weather"}]}""")) assertNull(bad, read(bad))
        assertNull(LayoutLogic.read(null))
        // Known, with nothing to draw in this version: the standard page with the layout's colors, not a broken one.
        val apps = read("""{"v":1,"accent":"teal","home":[{"type":"apps"},{"type":"actions","items":[{"label":"Board","app":"app_1"}]}]}""")!!
        assertEquals(emptyList<HomeSection>(), apps.sections); assertEquals(AccentChoice.Teal, apps.accent)
    }

    @Test fun `limits stay in their range, and each part comes once`() {
        assertEquals(listOf(HomeSection.Inbox(1), HomeSection.Projects(10), HomeSection.Chats(5)), home("""{"type":"inbox","limit":-4}""", """{"type":"projects","limit":99999999999}""", """{"type":"chats","limit":"many"}""", """{"type":"inbox","limit":7}""")!!.sections)
        val five = (1..5).map { card("""{"type":"text","text":"$it"}""", "c$it") }
        assertEquals(4, home(*five.toTypedArray())!!.sections.size)
    }

    @Test fun `a shortcut is one line and has no hidden signs`() {
        val s = home("""{"type":"actions","items":[{"label":"  Plan\u202e\u200b my\nday ","prompt":"one\n\ntwo"},{"label":"","prompt":"x"},{"label":"No text"},{"label":"${"a".repeat(60)}","prompt":"${"b".repeat(900)}"}]}""")!!.sections.single() as HomeSection.Actions
        assertEquals(HomeAction("Plan my day", "one two"), s.items[0])
        assertEquals(2, s.items.size); assertEquals(24, s.items[1].label.length); assertEquals(500, s.items[1].prompt.length)
    }

    @Test fun `a card keeps only what can be looked at`() {
        val tree = """{"type":"stack","children":[{"type":"text","text":"Fine"},{"type":"button","label":"Pay","send":"pay"},{"type":"image","src":"files/a.png","alt":"A"},{"type":"choices","options":["a","b"]},{"type":"form","children":[]},{"type":"grid","children":[{"type":"device","entity":"light.a"},{"type":"stat","label":"A","value":"1"}]},{"type":"sources","items":[{"title":"x","url":"https://example.com"}]}]}"""
        val ui = (home(card(tree))!!.sections.single() as HomeSection.Card).ui
        assertEquals(listOf("stack", "text", "grid", "stat"), types(ui.root))
        for (bad in listOf("""{"type":"button","label":"Pay"}""", """{"type":"stack","children":[{"type":"map","place":"x"}]}""", """{"type":"stat"}""", "7", """"text"""")) assertNull(bad, home(card(bad)))
        // Deeper than a card may be: the deep part goes, not the app.
        fun deep(n: Int): String = if (n == 0) """{"type":"text","text":"bottom"}""" else """{"type":"stack","children":[${deep(n - 1)},{"type":"text","text":"$n"}]}"""
        fun shown(n: Int) = texts((home(card(deep(n)))!!.sections.single() as HomeSection.Card).ui.root)
        assertTrue("bottom" in shown(4)); assertFalse("bottom" in shown(9)); assertTrue("the rest stays", "9" in shown(9))
    }

    @Test fun `a table with empty cells and yes or no is a table`() {
        val ui = (home(card("""{"type":"table","columns":["Day","Ran","Left"],"rows":[["Mon",true,3],["Tue",null,false]]}"""))!!.sections.single() as HomeSection.Card).ui
        val t = dev.dickey.hearth.feature.chat.Ui18.tableOf(ui.root)!!
        assertEquals(listOf(listOf("Mon", "Yes", "3"), listOf("Tue", "", "No")), t.rows.map { r -> r.map { cell -> cell.joinToString("") { it.text } } })
    }

    @Test fun `the menu takes the parts it knows, and Controls is never hidden`() {
        fun menu(s: String) = read("""{"v":1,"menu":$s}""")?.menu
        assertEquals(MenuLayout(listOf(MenuPart.Files, MenuPart.Chats), setOf(MenuPart.Brain)), menu("""{"order":["files","settings","chats","files",7],"hidden":["brain","controls","inbox"]}"""))
        for (bad in listOf("{}", "[]", "7", "null", """{"order":"files"}""", """{"hidden":["controls"]}""", """{"order":["search"]}""")) assertNull(bad, menu(bad))
        // On top of a home; and a wrong menu costs only the menu.
        assertEquals(setOf(MenuPart.Files), read("""{"v":1,"menu":{"hidden":["files"]},"home":[{"type":"chats"}]}""")!!.menu!!.hidden)
        read("""{"v":1,"menu":7,"home":[{"type":"chats"}]}""")!!.let { assertNull(it.menu); assertEquals(1, it.sections.size) }
        // Without a home: the standard one, and the rest of the layout.
        read("""{"v":1,"accent":"teal"}""")!!.let { assertEquals(AccentChoice.Teal, it.accent); assertEquals(emptyList<HomeSection>(), it.sections) }
        val all = MenuPart.entries
        assertEquals(listOf(MenuPart.Files, MenuPart.Projects, MenuPart.Chats, MenuPart.Controls), LayoutLogic.menuOrder(MenuLayout(listOf(MenuPart.Files), setOf(MenuPart.Brain)), all))
        assertEquals("what the server does not have is not there", listOf(MenuPart.Chats, MenuPart.Files), LayoutLogic.menuOrder(MenuLayout(listOf(MenuPart.Projects, MenuPart.Chats), emptySet()), listOf(MenuPart.Files, MenuPart.Chats)))
    }

    @Test fun `a gap in a chart has no unit`() {
        assertEquals("–", dev.dickey.hearth.feature.chat.chartValue(Double.NaN, "mi")); assertEquals("3 mi", dev.dickey.hearth.feature.chat.chartValue(3.0, "mi"))
    }

    @Test fun `a shortcut keeps what was typed`() {
        assertEquals("Plan my day", LayoutLogic.put("", "Plan my day")); assertEquals("Plan my day", LayoutLogic.put(" \n", "Plan my day"))
        assertEquals("Buy milk\n\nPlan my day", LayoutLogic.put("Buy milk ", "Plan my day"))
        assertEquals("a second tap adds nothing", "Plan my day", LayoutLogic.put("Plan my day", "Plan my day"))
    }

    @Test fun `recent chats are the plain ones, latest first`() {
        val all = listOf(ChatSummary("a", "A", lastAt = 1), ChatSummary("p", "P", lastAt = 9, projectId = "x"), ChatSummary("g", "G", lastAt = 8, deletedAt = 5), ChatSummary("n", "N", lastAt = 7, kind = ChatKind.Auto), ChatSummary("b", "B", lastAt = 3))
        assertEquals(listOf("b", "a"), LayoutLogic.recent(all).map { it.id })
    }

    @Test fun `the server says whether it has layouts`() {
        assertTrue(ServerFeatures.of(parseObject("""{"layout":1}""")).layout)
        for (s in listOf("{}", """{"layout":0}""", """{"apps":1}""")) assertFalse(s, ServerFeatures.of(parseObject(s)).layout)
    }

    // ---- in the chat

    private val set = """{"kind":"layout","action":"set","profile":"personal","rev":7,"previous":6,"note":"Teal,\ninbox first"}"""
    private fun live(details: String, failed: Boolean = false): Transcript {
        var t = TranscriptReducer.applyEvent(Transcript(), parseObject("""{"type":"tool_execution_start","toolCallId":"1","toolName":"hearth_layout","args":{}}""")!!, 1L)
        t = TranscriptReducer.applyEvent(t, parseObject("""{"type":"tool_execution_end","toolCallId":"1","toolName":"hearth_layout","isError":$failed,"result":{"content":[{"type":"text","text":"ok"}],"details":$details}}""")!!, 2L)
        return t
    }
    private fun cards(t: Transcript) = ChatLogic.rows(t, null).filterIsInstance<Row.HomeChanged>()

    @Test fun `a new layout is a card in the chat, other results are not`() {
        assertEquals(LayoutChange("personal", 7, 6, "Teal, inbox first"), cards(live(set)).single().change)
        assertEquals(emptyList<Row>(), cards(live(set, failed = true)))
        for (d in listOf("null", "{}", """{"kind":"layout","action":"card_set","profile":"personal","rev":7,"card":"water"}""", """{"kind":"app","action":"edit","rev":7,"previous":6,"profile":"personal"}""", """{"kind":"layout","action":"set","profile":"personal"}""")) assertEquals(d, emptyList<Row>(), cards(live(d)))
    }

    @Test fun `the card stands under the work, and is there again when the chat is read from the server`() {
        val rows = ChatLogic.rows(live(set), null)
        assertTrue(rows.indexOfFirst { it is Row.HomeChanged } == rows.indexOfFirst { it is Row.Working } + 1)
        val stored = """{"type":"message","id":"e2","timestamp":"2027-01-05T10:00:00.000Z","message":{"role":"toolResult","toolCallId":"1","toolName":"hearth_layout","content":[{"type":"text","text":"ok"}],"isError":false,"details":$set}}"""
        val t = TranscriptReducer.fromEntries(listOf(parseObject(stored)!!))
        assertEquals(LayoutChange("personal", 7, 6, "Teal, inbox first"), cards(t).single().change)
    }
}

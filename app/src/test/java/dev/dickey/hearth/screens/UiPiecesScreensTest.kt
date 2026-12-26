package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.MsgCtx
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The newer parts of the `ui` block on the screen (issue #38), 420 wide, dark, light and with large type. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w420dp-h1800dp-xhdpi")
class UiPiecesScreensTest {
    @get:Rule val rule = createComposeRule()

    @org.junit.Before fun fresh() { dev.dickey.hearth.feature.chat.UiGuard.resetForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext()) }

    private fun reply(name: String) = javaClass.classLoader!!.getResource("fixtures/ui-pieces/$name.md")!!.readText()
    private fun block(json: String) = "```ui\n$json\n```"

    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var large by mutableStateOf(false)
    private var text by mutableStateOf("")
    /** The time for figures that count down: June 1, 2026, noon in UTC, unless a test moves it. */
    private var clock = 1780315200000L

    private fun show(md: String) {
        text = md
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false), dev.dickey.hearth.feature.chat.LocalUiClock provides { clock }, LocalDensity provides Density(d.density, if (large) 1.3f else 1f)) {
                    Column(Modifier.testTag("shot").width(420.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(text, false) }
                }
            }
        }
        rule.waitForIdle()
    }
    private fun change(md: String) { text = md; rule.waitForIdle() }
    /** Every text on the screen, for the message of a failed check. */
    private fun seen(): String = rule.onAllNodes(androidx.compose.ui.test.isRoot(), useUnmergedTree = true).fetchSemanticsNodes().joinToString(" | ") { root ->
        val out = ArrayList<String>()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) { if (n.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Text)) n.config[androidx.compose.ui.semantics.SemanticsProperties.Text].forEach { a -> out += a.text }; n.children.forEach(::walk) }
        walk(root); out.joinToString(" / ")
    }
    private fun has(t: String) { if (rule.onAllNodesWithText(t, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) throw AssertionError("no \"$t\" on the screen: " + seen()) }
    private fun hasNot(t: String) = assertEquals("\"$t\" is on the screen", 0, rule.onAllNodesWithText(t, useUnmergedTree = true).fetchSemanticsNodes().size)

    @Test fun `a week of workouts is lanes over the days, with the sessions behind tabs`() {
        show(reply("workout"))
        has("The week"); has("Mon"); has("Sun"); has("Strength"); has("Full A"); has("30 min"); has("off"); has("Squat"); has("3 x 8")
        rule.onNodeWithText("Notes").performClick(); rule.waitForIdle()
        has("Rest days: walking and stretching are fine")
        assertTrue(rule.onAllNodesWithContentDescription("leaf").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun `a budget is one whole bar with each part named once, and money has its sign in front`() {
        show(reply("budget"))
        has("$740"); has("18% of income"); has("Rent"); has("$1,450 · 42%"); has("Total $3,460");
        assertTrue(rule.onAllNodesWithContentDescription("35 of 100").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun `a garden bed is drawn with every label readable`() {
        show(reply("garden"))
        assertTrue(rule.onAllNodesWithContentDescription("4x8 ft bed, north at the top").fetchSemanticsNodes().isNotEmpty())
        has("4x8 ft bed, north at the top")
    }

    @Test fun `picking a tip moves every figure that follows it`() {
        show(reply("tip"))
        has("$15.55"); has("$101.95"); has("$33.98")
        rule.onNodeWithText("20").performClick(); rule.waitForIdle()
        has("$17.28"); has("$103.68"); has("$34.56"); hasNot("$33.98")
    }

    @Test fun `a slider, a switch, ticks, hidden answers and a timer`() {
        show(reply("controls"))
        has("10 km"); has("60"); has("1:30"); has("Start"); hasNot("42.2 km"); has("Tap to show")
        rule.onNodeWithText("Hilly route (adds 10%)").performClick(); rule.waitForIdle()
        has("66")
        rule.onNodeWithText("7 min").performClick(); rule.waitForIdle()
        has("77")
        rule.onNodeWithText("How far is a marathon?").performClick(); rule.waitForIdle()
        has("42.2 km")
        rule.onNodeWithText("Shoes").performClick(); rule.waitForIdle()
        assertTrue(rule.onAllNodesWithContentDescription("check").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun `a wide table keeps its grid and writes the long column under each row`() {
        show(reply("vacuums"))
        has("MODEL"); has("RATING"); hasNot("NOTES"); has("Notes: Premium; mops, self-emptying base"); has("4.8 ★")
        assertTrue(rule.onAllNodesWithContentDescription("96 of 100").fetchSemanticsNodes().isNotEmpty())
    }

    private fun place(t: String) = rule.onAllNodesWithText(t, useUnmergedTree = true).fetchSemanticsNodes().also { assertEquals("$t once: " + seen(), 1, it.size) }.first().boundsInRoot

    @Test fun `three things on a phone stand side by side, with what is compared over each row`() {
        val rows = """[["Deep clean","weakest","good","best"],["Cords and cables","misses corners","best tangle handling","fine"],["Price","$300",{"text":"$150","icon":"check","tone":"good"},"$90"]]"""
        for (big in listOf(false, true)) {
            large = big; if (big) change(block("""{"type":"table","columns":["","Robot","Stick","Canister"],"rows":$rows}""")) else show(block("""{"type":"table","columns":["","Robot","Stick","Canister"],"rows":$rows}"""))
            val heads = listOf("ROBOT", "STICK", "CANISTER").map(::place); val cells = listOf("misses corners", "best tangle handling", "fine").map(::place)
            assertEquals("one line of headings", 1, heads.map { it.bottom }.toSet().size)
            assertEquals("one row", 1, cells.map { it.top }.toSet().size)
            heads.zip(cells).forEach { (h, x) -> assertEquals("under its heading", h.left, x.left, 1f) }
            assertTrue("the name of the row is over it", place("Cords and cables").bottom <= cells[0].top)
            assertTrue(rule.onAllNodesWithContentDescription("check").fetchSemanticsNodes().isNotEmpty())
            assertTrue("nothing leaves the screen", place("best").right <= 420 * 2)
        }
        large = false
        // The same in a table of the text itself; a tap on a heading sorts it.
        change("| Planet | Diameter | Moons | Length of day | Distance from the sun |\n|---|---|---|---|---|\n| Saturn | 120,536 km | 274 | 10.7 h | 1.43 billion km |\n| Earth | 12,756 km | 1 | 24 h | 150 million km |")
        assertTrue(place("Saturn").top < place("Earth").top); assertEquals(place("274").left, place("MOONS").left, 1f)
        rule.onNodeWithText("MOONS").performClick(); rule.waitForIdle()
        assertTrue(place("Earth").top < place("Saturn").top)
    }

    @Test fun `a word that has no room beside the others keeps the rows as they were`() {
        show(block("""{"type":"table","columns":["","Administration","Transportation","Accommodation"],"rows":[["Paid by","Representatives","Municipalities","Organizations"]]}""")); large = true; rule.waitForIdle()
        has("Administration"); has("Representatives"); assertTrue(place("Representatives").top < place("Municipalities").top)
    }

    @Test fun `a tone behind the last column, sides read by name and piles on one scale`() {
        show(reply("fits"))
        has("Fern 2"); has("1.9 kg"); has("Pitch time"); has("15 min"); has("Coast"); has("$120 · $90 · $110")
        // The tone is the color of a cell, never a word in it, and nothing fell apart into its words.
        hasNot("good"); hasNot("warn"); hasNot("bad"); hasNot("Part of this layout could not be drawn")
    }

    /** Whether every text [t] on the screen stands at the right of its column. */
    private fun right(t: String): Boolean {
        val all = rule.onAllNodesWithText(t, useUnmergedTree = true).fetchSemanticsNodes().map { n ->
            val out = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
            n.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(out)
            out.first().layoutInput.style.textAlign == androidx.compose.ui.text.style.TextAlign.End
        }
        assertEquals("\"$t\" stands one way: " + seen(), 1, all.toSet().size)
        return all.first()
    }

    @Test fun `a column stands left or right as one, its heading too`() {
        show(reply("fits"))
        for (t in listOf("PRICE", "$240")) assertTrue("$t is right", right(t))
        change(block("""{"type":"compare","columns":["Fern 2","Oak 4"],"rows":[{"label":"Sleeps","Fern 2":"2","Oak 4":"4"},{"label":"Pitch time","Fern 2":"6 min","Oak 4":"15 min"},{"label":"Price","Fern 2":"$180","Oak 4":"$310"}]}"""))
        for (t in listOf("FERN 2", "2", "6 min", "$180", "OAK 4", "4", "15 min", "$310")) assertTrue("$t is left", !right(t))
        change("| Item | Cost | Size |\n|---|---|---|\n| Rope | $12 | 3 |\n| Tarp | $40 | 2 m |")
        for (t in listOf("COST", "$12", "$40")) assertTrue("$t is right", right(t))
        for (t in listOf("SIZE", "3", "2 m")) assertTrue("$t is left", !right(t))
    }

    @Test fun `a chart has its name over it`() {
        show(reply("fits"))
        val name = rule.onAllNodesWithText("Cost of three trips", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(seen(), 1, name.size)
        val under = rule.onAllNodesWithText("Coast", useUnmergedTree = true).fetchSemanticsNodes().first()
        assertTrue(name.first().boundsInRoot.bottom <= under.boundsInRoot.top)
    }

    @Test fun `a table that fits is drawn as it always was`() {
        show(block("""{"type":"table","columns":["Planet","Moons"],"rows":[["Earth","1"],["Mars","2"]]}"""))
        has("PLANET"); has("Mars"); hasNot("Moons: 2")
    }

    @Test fun `a part that cannot be read is its words, never an empty card`() {
        show(block("""{"type":"stack","children":[{"type":"draw","caption":"The bed from above","shapes":[{"shape":"blob","label":"Peas"}]},{"type":"slider","name":"a","label":"Amount","min":5,"max":5},{"type":"text","text":"Still here"}]}"""))
        has("Still here"); has("Part of this layout could not be drawn")
        assertTrue(rule.onAllNodesWithText("The bed from above", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText("Amount", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun `a drawing whose labels have no room lists them under it by number`() {
        show(block("""{"type":"draw","width":100,"height":40,"shapes":[{"shape":"label","x":50,"y":20,"text":"first of all"},{"shape":"label","x":50,"y":20,"text":"second here"},{"shape":"label","x":50,"y":20,"text":"third here"},{"shape":"label","x":50,"y":20,"text":"fourth here"},{"shape":"label","x":50,"y":20,"text":"fifth here"},{"shape":"label","x":50,"y":20,"text":"sixth has no room"}]}"""))
        has("1 sixth has no room")
    }

    @Test fun `a figure counts down by itself and says when it was over`() {
        show(block("""{"type":"stack","row":true,"children":[{"type":"stat","label":"Bread out","until":"2026-06-01T12:01:05Z"},{"type":"stat","label":"Guests","until":"2026-06-03T14:00:00Z"}]}"""))
        has("1:05"); has("2 days 2 h")
        clock += 5_000; rule.mainClock.advanceTimeBy(1_100); rule.waitForIdle(); has("1:00")
        clock += 60_000; rule.mainClock.advanceTimeBy(1_100); rule.waitForIdle(); has("Just ended")
        clock += 5 * 60_000; rule.mainClock.advanceTimeBy(60_100); rule.waitForIdle(); has("Ended 5 min ago"); has("2 days 1 h")
    }

    @Test fun `a small line stands beside its words, and a cell of nothing else says its newest number`() {
        show(block("""{"type":"stack","children":[{"type":"table","columns":["City","Rain"],"rows":[["Oslo",{"spark":[3,5,4,9]}],["Rome",{"text":"dry","spark":[2,1,1]}]]},{"type":"pairs","items":[{"label":"Weight","spark":[71,70.5,70.2]}]},{"type":"stat","label":"Sleep","value":"7 h","spark":[6,8,7]}]}"""))
        has("9"); has("dry"); has("70.2"); has("7 h")
        assertEquals(4, listOf("3 to 9, lowest 3, highest 9", "2 to 1, lowest 1, highest 2", "71 to 70.2, lowest 70.2, highest 71", "6 to 7, lowest 6, highest 8").count { w -> rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(w, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() })
    }

    /** The pictures in docs/screenshots/ui-pieces: an example reply dark, light and with large type. One reply a test: all of them in one run out of memory. */
    private fun pictures(name: String) {
        show(reply(name))
        for ((suffix, t, big) in listOf(Triple("dark", ThemeChoice.Dark, false), Triple("light", ThemeChoice.Light, false), Triple("large", ThemeChoice.Dark, true))) {
            theme = t; large = big; rule.waitForIdle()
            rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/ui-pieces/$name-$suffix.png", RoborazziOptions())
        }
    }
    @Test fun `pictures of the workout`() = pictures("workout")
    @Test fun `pictures of the budget`() = pictures("budget")
    @Test fun `pictures of the garden`() = pictures("garden")
    @Test fun `pictures of the tip`() = pictures("tip")
    @Test fun `pictures of the vacuums`() = pictures("vacuums")
    @Test fun `pictures of the running plan`() = pictures("running")
    @Test fun `pictures of the planets`() = pictures("planets")
    @Test fun `pictures of the heat pump`() = pictures("heatpump")
    @Test fun `pictures of the controls`() = pictures("controls")
    @Test fun `pictures of figures that move`() = pictures("moments")
    @Test fun `pictures of a quote and of when everyone is free`() = pictures("asked")
    @Test fun `pictures of the tents`() = pictures("fits")
}

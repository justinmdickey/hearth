package dev.dickey.hearth.screens

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ApprovalEntry
import dev.dickey.hearth.feature.brain.AutomationsContent
import dev.dickey.hearth.feature.brain.KnowledgeContent
import dev.dickey.hearth.feature.brain.MemoryContent
import dev.dickey.hearth.feature.brain.SkillsContent
import dev.dickey.hearth.feature.library.ActionRows
import dev.dickey.hearth.feature.sessions.TopicsContent
import dev.dickey.hearth.feature.shell.ApprovalsContent
import dev.dickey.hearth.feature.shell.Connector
import dev.dickey.hearth.feature.shell.ControlsContent
import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.Note
import dev.dickey.hearth.model.Skill
import dev.dickey.hearth.model.Topic
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupPick
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.GroupSwitchRow
import dev.dickey.hearth.ui.components.PickChip
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.LocalHearthColors
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The groups every page is made of: what they look like, what can be tapped, and the pages no other test draws. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class GroupsTest {
    @get:Rule val rule = createComposeRule()
    private lateinit var c: HearthColors

    private fun show(theme: ThemeChoice = ThemeChoice.Dark, sheet: Boolean = false, content: @Composable () -> Unit) = rule.setContent {
        HearthTheme(theme, AccentChoice.Gold) {
            c = if (sheet) Hearth.colors.onSheet() else Hearth.colors
            CompositionLocalProvider(LocalHearthColors provides c) { Box(Modifier.fillMaxSize().background(c.background)) { content() } }
        }
    }
    private fun picture(tag: String): Bitmap = rule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
    private fun Bitmap.at(x: Int, y: Int) = Color(getPixel(x, y))
    private fun same(what: String, want: Color, got: Color) = assertTrue("$what: want $want got $got", listOf(want.red - got.red, want.green - got.green, want.blue - got.blue).all { kotlin.math.abs(it) < 0.012f })
    @Composable private fun Room(h: Int) = Box(Modifier.fillMaxWidth().height(h.dp))

    @Test fun `a group is lifted, with a line around it and between its rows`() {
        show { Group(Modifier.width(200.dp).testTag("g")) { Room(40); Room(0); Room(40); Room(40) } }
        val b = picture("g"); val x = b.width / 2; val dp = b.width / 200
        assertEquals(120 * dp, b.height)
        same("fill", c.surface, b.at(x, 20 * dp)); assertNotEquals(c.surface, c.background)
        for (y in listOf(1, 40 * dp + 1, 80 * dp + 1, b.height - 2)) same("line at $y", c.hairline, b.at(x, y))
        same("left", c.hairline, b.at(1, 60 * dp)); same("right", c.hairline, b.at(b.width - 2, 60 * dp))
        // Round at the corner: the page shows there.
        same("corner", c.background, b.at(0, 0))
        same("no line for what takes no room", c.surface, b.at(x, 44 * dp))
    }

    @Test fun `the rows of a list draw the same group`() {
        show { Column { repeat(3) { i -> Box(Modifier.width(200.dp).height(40.dp).testTag("r$i").groupPart(i == 0, i == 2)) } } }
        val top = picture("r0"); val mid = picture("r1"); val end = picture("r2"); val x = top.width / 2; val dp = top.width / 200
        for ((n, b) in listOf("top" to top, "mid" to mid, "end" to end)) { same("$n fill", c.surface, b.at(x, 20 * dp)); same("$n over", c.hairline, b.at(x, 1)); same("$n side", c.hairline, b.at(1, 20 * dp)) }
        same("open below", c.surface, top.at(x, top.height - 2)); same("open below", c.surface, mid.at(x, mid.height - 2)); same("closed", c.hairline, end.at(x, end.height - 2))
        same("round above", c.background, top.at(0, 0)); same("round below", c.background, end.at(0, end.height - 1))
    }

    @Test fun `on a sheet a group is a step lighter than the sheet`() {
        show(sheet = true) { Group(Modifier.width(200.dp).testTag("g")) { Room(40); Room(40) } }
        val b = picture("g"); val dp = b.width / 200
        same("fill", c.surface, b.at(b.width / 2, 20 * dp)); same("line", c.hairline, b.at(b.width / 2, 40 * dp + 1))
        assertEquals(3, setOf(c.background, c.surface, c.hairline).size); assertNotEquals(c.surface, c.block)
    }

    @Test fun `a row that opens something has the mark, answers a finger and is large enough`() {
        var n = 0
        show { Column { GroupRow("Opens", Modifier.testTag("opens"), onClick = { n++ }); GroupRow("Says", Modifier.testTag("says")) } }
        val opens = rule.onNodeWithTag("opens"); opens.assertHeightIsAtLeast(56.dp)
        val before = picture("opens"); val dp = before.width / 390
        fun ink(b: Bitmap) = (b.width - 40 * dp until b.width - 12 * dp).any { px -> (0 until b.height).any { y -> Color(b.getPixel(px, y)).red > 0.25f } }
        assertTrue("no mark", ink(before)); assertTrue("a mark on a row that opens nothing", !ink(picture("says")))
        opens.performTouchInput { down(center) }; rule.mainClock.advanceTimeBy(300)
        same("pressed", c.track, picture("opens").at(4, 4)); opens.performTouchInput { up() }; rule.waitForIdle(); assertEquals(1, n)
        assertEquals(0, rule.onAllNodes(hasTestTag("says") and hasClickAction()).fetchSemanticsNodes().size)
    }

    @Test fun `a row with a switch is two targets`() {
        var open = 0; var on by mutableStateOf(false)
        show { GroupSwitchRow("News", on, { on = it }, second = "Every day", onOpen = { open++ }) }
        val sw = rule.onNodeWithContentDescription("News"); sw.assertHeightIsAtLeast(48.dp); sw.assertWidthIsAtLeast(48.dp)
        sw.performClick(); rule.waitForIdle(); assertEquals(true, on); assertEquals(0, open)
        rule.onNodeWithText("News").performClick(); assertEquals(1, open); assertEquals(true, on)
    }

    @Test fun `the one in use is marked and said`() {
        show { Column { GroupPick("One", true, {}, Modifier.testTag("one")); GroupPick("Two", false, {}, Modifier.testTag("two")) } }
        rule.onNodeWithTag("one").assertIsSelected()
        assertNotEquals(picture("one").at(4, 4), picture("two").at(4, 4))
        rule.onNodeWithTag("two").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
    }

    @Test fun `a button can be seen and takes a finger`() {
        var n = 0
        show { Column { PillButton("Stop", { n++ }, Modifier.testTag("b"), quiet = true); PickChip("Files", false, {}, Modifier.testTag("chip")) } }
        rule.onNodeWithTag("b").assertHeightIsAtLeast(48.dp); rule.onNodeWithTag("chip").assertHeightIsAtLeast(48.dp)
        val b = picture("b"); val x = b.width / 2
        assertTrue("no line around it", (0 until b.height / 2).any { y -> val p = b.at(x, y); kotlin.math.abs(p.red - c.buttonLine.red) < 0.012f }); assertNotEquals(c.buttonLine, c.hairline)
        // The edge of the 48 dp, outside the drawn pill.
        rule.onNodeWithTag("b").performTouchInput { down(androidx.compose.ui.geometry.Offset(width / 2f, 2f)); up() }; rule.waitForIdle(); assertEquals(1, n)
    }

    @Test fun `a button grows with its words`() {
        var big by mutableStateOf(1f)
        show { CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, big)) { Column { PillButton("Delete", {}, Modifier.testTag("b"), danger = true) } } }
        fun height(n: androidx.compose.ui.test.SemanticsNodeInteraction): Float = with(rule.density) { n.fetchSemanticsNode().boundsInRoot.height.toDp().value }
        fun words() = height(rule.onNodeWithText("Delete", useUnmergedTree = true))
        val usual = words(); rule.onNodeWithTag("b").assertHeightIsEqualTo(48.dp)
        // At the largest size the pill is taller than 48 dp, so its target is the pill itself.
        big = 2f; rule.waitForIdle()
        assertTrue("the words are ${words()} dp high, they were $usual", words() > usual * 1.6f)
        val room = height(rule.onNodeWithTag("b")) - words()
        assertTrue("only $room dp above and below large words", room >= 26f)
    }

    // ---- the pages no other test draws, at the size of a common phone, and narrow with large type

    private var big by mutableStateOf(1f)
    private fun look(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            val d = LocalDensity.current
            HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, big)) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { Box(if (big > 1f) Modifier.width(360.dp) else Modifier.fillMaxSize()) { content() } } } }
        }
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/groups/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; big = 1.5f; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/groups/$name-large.png", RoborazziOptions())
        big = 1f; rule.waitForIdle()
    }
    private val autos = listOf(Automation("1", "Morning news", "Weekdays at 8:00 AM", "0 8 * * 1-5"), Automation("2", "Water the plants on the balcony", "Sundays at 9:00 AM", "0 9 * * 0", enabled = false))

    @Test fun controls() { look("controls") { ControlsContent({ it != Connector.Shell }, true, 2, 1, autos, {}, {}, { _, _ -> }, {}) }; rule.onNodeWithText("1 needs you").assertIsDisplayed() }
    @Test fun approvals() {
        fun e(id: String, what: String, result: String) = ApprovalEntry(id, "c$id", "Garden plan", null, what, "Files", result, 1_764_600_000_000, null)
        look("approvals") { ApprovalsContent(listOf("c1" to "Trip to the lake"), listOf(e("1", "Write plan.md", "allow"), e("2", "Delete old-notes.txt", "deny")), {}, {}) }
        rule.onNodeWithText("Trip to the lake").assertIsDisplayed()
    }
    @Test fun topics() = look("topics") { TopicsContent(listOf(Topic("a", "2026-02-03T09:12:00Z", "Bulbs for the north bed"), Topic("b", "2026-02-01T18:40:00Z", "A bike that fits"), Topic("c", "2026-01-30T07:05:00Z", null)), "a", "", {}, {}) }
    @Test fun skills() = look("skills") { SkillsContent(listOf(Skill("1", "Recipes", "Scales a recipe to the people who come", "x"), Skill("2", "Letters", "", "x", enabled = false)), {}, {}, {}, {}) }
    @Test fun automations() = look("automations") { AutomationsContent(autos, {}, {}, {}, {}) }
    @Test fun knowledge() = look("knowledge") { KnowledgeContent(listOf(Note("1", "House", "Rooms, meters and who fixes what", ""), Note("2", "Garden", "", "")), {}, {}, {}, {}) }
    @Test fun memory() = look("memory") { MemoryContent(listOf(Fact("1", "Likes the window seat", "preference"), Fact("2", "Prefers short answers, and a list only when there is something to compare", "preference"), Fact("3", "The bike is a 56 cm frame", "fact")), {}, {}, { _, _ -> }, {}, {}, startSearching = true) }
    @Test fun fileActions() = look("file-actions") { val s = Hearth.colors.onSheet(); CompositionLocalProvider(LocalHearthColors provides s) { Box(Modifier.background(s.background)) { ActionRows(true, false, false, {}, {}, {}, {}, {}) } } }
}

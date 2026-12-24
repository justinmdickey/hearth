package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.layout.size
import dev.dickey.hearth.feature.inbox.SnoozeChoice
import dev.dickey.hearth.feature.inbox.SnoozeChoices
import dev.dickey.hearth.feature.share.ShareContent
import dev.dickey.hearth.feature.share.Shared
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AgainUi
import dev.dickey.hearth.feature.chat.ChangeContent
import dev.dickey.hearth.feature.chat.EffortContent
import dev.dickey.hearth.feature.chat.SideContent
import dev.dickey.hearth.feature.chat.SideUi
import dev.dickey.hearth.feature.profiles.ModelPickerContent
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.OnSheet
import dev.dickey.hearth.model.AgainAsk
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.ui.theme.hearthColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A sheet stands out from the page, and what is on it stands out from the sheet. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class SheetsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `page, sheet, group and what lies in a group are four steps, in dark and light`() {
        for (dark in listOf(true, false)) {
            val page = hearthColors(dark, AccentChoice.Gold); val sheet = page.onSheet()
            assertEquals(page.surface, sheet.background); assertEquals(page.raised, sheet.surface)
            assertEquals("each differs from what it lies on", 4, setOf(sheet.background, sheet.surface, sheet.raised, sheet.hairline).size)
            assertEquals("a sheet over a sheet is no lighter", sheet, sheet.onSheet())
        }
    }

    @Test fun `what is in a sheet draws with its colors, also in a sheet over a sheet`() {
        var page: HearthColors? = null; var one: HearthColors? = null; var two: HearthColors? = null
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { page = Hearth.colors; HSheet({}) { one = Hearth.colors; HSheet({}) { two = Hearth.colors } } } }
        rule.waitForIdle()
        assertEquals(page!!.surface, one!!.background); assertEquals(page!!.raised, one!!.surface); assertEquals(one!!.background, two!!.background)
    }

    /** The sheet is the group's color of the page, its groups are lighter: never the other way round. */
    @Test fun `a sheet is on surface and its groups are on raised`() {
        for ((name, sheet) in listOf<Pair<String, @Composable () -> Unit>>(
            "snooze" to { SnoozeChoices(listOf(SnoozeChoice("In 1 hour", "", 0L)), {}) },
            "share" to { ShareContent(Shared("A line", emptyList()), emptyList(), null, emptyList(), null, {}) {} },
        )) sheets[name] = sheet
        var name by mutableStateOf("snooze"); var theme by mutableStateOf(ThemeChoice.Dark); lateinit var page: HearthColors
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { page = Hearth.colors; OnSheet { s -> Box(Modifier.size(390.dp, 300.dp).background(s).testTag("sheet")) { sheets.getValue(name)() } } } }
        for (n in sheets.keys) for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) {
            name = n; theme = t; rule.waitForIdle()
            val p = rule.onNodeWithTag("sheet").captureToImage().asAndroidBitmap()
            val seen = (0 until p.height).map { p.getPixel(p.width * 3 / 4, it) }.toSet()
            assertEquals("$n $t: the sheet", page.surface.toArgb(), p.getPixel(2, p.height - 2))
            assertTrue("$n $t: its groups", page.raised.toArgb() in seen)
        }
    }
    private val sheets = linkedMapOf<String, @Composable () -> Unit>()

    @Test fun `every bottom sheet is the shared one`() {
        val at = java.io.File("src/main/java").walk().filter { it.extension == "kt" && Regex("\\bModalBottomSheet\\(").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(listOf("ChatHeader.kt"), at)
    }

    /** The content on the colors a sheet gives it: a field in a real sheet never comes to rest in a test. */
    private fun look(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { OnSheet { sheet -> Box(Modifier.fillMaxSize().padding(top = 40.dp).background(sheet).padding(top = 24.dp)) { content() } } } }
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/sheets/$name-$n.png", RoborazziOptions()) }
    }
    @Test fun models() = listOf("Opus", "Sonnet", "Haiku").map { ModelInfo(it.lowercase(), it, "claude-code", null) }.let { m -> look("models") { ModelPickerContent(m, mapOf("claude-code" to "Claude Code"), m[0].ref, emptyList(), "Work", null, false, {}, {}) } }
    @Test fun effort() = look("effort") { EffortContent(listOf("low", "medium", "high"), "medium", "Opus", {}) }
    @Test fun side() = look("side") { SideContent(SideUi(open = true, text = "How deep do bulbs go?"), ReplyEnv(), {}, {}, {}, {}, {}) }
    @Test fun change() = look("change") { ChangeContent(AgainUi("m1", true, AgainAsk(true, null, "How wide?", true), "How wide is the bed?"), {}, {}, {}) }
}

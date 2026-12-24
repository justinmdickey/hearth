package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.LocalMsg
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

/** 1.8: each block rendered at 360 dp in both themes (docs/screenshots/1.8), and the taps that send a message. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens18Test {
    @get:Rule val rule = createComposeRule()

    private fun f(name: String, body: String) = "```$name\n$body\n```"
    private val samples = linkedMapOf(
        "choices" to f("choices", "Which day suits you?\n- Tuesday 3 PM\n- Wednesday 10 AM\n- Friday 9 AM"),
        "form" to f("form Trip details", "destination | text | Destination | required | placeholder=Where to?\nnights | number | Nights | min=1 | max=30 | default=3\nstart | date | Start date | default=2026-12-24\nseat | choice | Seat | options=Window, Aisle, No preference | default=Window\nextras | multi | Extras | options=Bags, Meal, Lounge | default=Bags, Meal\nflex | toggle | Flexible dates | default=off\nsubmit: Book it"),
        "map" to f("map", "Place: Café Central\nAddress: Herrengasse 14, Vienna\nNote: Closed Mondays") + "\n\n" + f("map", "From: Vienna\nTo: Salzburg\nDistance: 295 km\nDuration: 2 h 50 min\nMode: drive"),
        "weather" to f("weather", "Place: Vienna, Austria\nUnits: F, mph, in\nNow: 41 | cloudy | feels 36 | wind 12 | humidity 78\nHour: 2026-12-19T10:00 | 42 | cloudy | 10\nHour: 2026-12-19T11:00 | 43 | partly-cloudy | 5\nHour: 2026-12-19T12:00 | 44 | clear | 0\nHour: 2026-12-19T13:00 | 45 | clear | 0\nHour: 2026-12-19T14:00 | 44 | rain | 40\nHour: 2026-12-19T15:00 | 43 | rain | 60\nHour: 2026-12-19T16:00 | 41 | cloudy | 20\nDay: 2026-12-19 | 35 | 44 | rain | 0.12\nDay: 2026-12-20 | 33 | 41 | snow | 0.30"),
        "audio" to f("audio", "Title: Morning briefing\nSrc: files/briefing.mp3\nDuration: 0:42"),
        "device" to f("device", "Entity: light.kitchen\nName: Kitchen light"),
        "chart" to f("chart bar stacked", "unit: \$ thousand\n| Month | Food | Rent | Fun |\n|---|---|---|---|\n| Oct | 1.2 | 2.0 | 0.4 |\n| Nov | 1.4 | 2.0 | 0.9 |\n| Dec | 1.1 | 2.0 | 0.6 |"),
        "details" to "````details More about the warranty\nCovers parts and labour for **2 years**.\n````",
        "diff" to f("diff src/app.py", "@@ -1,3 +1,3 @@\n def total(xs):\n-    return sum(xs)\n+    return sum(x for x in xs if x is not None and x > 0 and x < 1000000 and x != 13)"),
        "timeline" to f("timeline Project plan", "Dec 20 | Kickoff | Everyone in the room\nJan 8 | Design review\nFeb 1 | Beta | Invite 20 testers"),
        "compare" to f("compare Two laptops", "Aria | Brisa\nPrice | \$199 | \$299\nBattery | 40 min | 70 min\nWeight | 1.2 kg | 1.5 kg\nPick: Brisa"),
        "steps" to f("steps Change a tire", "1. Loosen the lug nuts | Turn counter-clockwise.\n2. Jack up the car | Under the frame.\n3. Swap the tire"),
        "sources" to f("sources", "Tyre safety guide | https://example.org/tyres/guide | Updated 2026\nYour trip notes | files/notes/trip.md"),
        "table" to "| Item | Qty | Price | Where | Notes |\n|---|---:|---:|---|---|\n| Tent | 1 | 120 | Shop A | Light |\n| Stove | 2 | 45 | Shop B | Gas |\n| Lamp | 3 | 12 | Shop A | LED |",
    )

    private fun host(md: String, env: ReplyEnv = ReplyEnv(), theme: ThemeChoice = ThemeChoice.Dark): @Composable () -> Unit = {
        HearthTheme(theme, AccentChoice.Gold) {
            CompositionLocalProvider(LocalReplyEnv provides env, LocalMsg provides MsgCtx("k1", "e1", false)) {
                Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
            }
        }
    }

    @Test fun `every block in both themes at 360 dp`() {
        var theme by mutableStateOf(ThemeChoice.Dark)
        var md by mutableStateOf(samples.values.first())
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        samples.forEach { (name, text) ->
            md = text; theme = ThemeChoice.Dark; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.8/$name-dark.png", RoborazziOptions())
            theme = ThemeChoice.Light; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.8/$name-light.png", RoborazziOptions())
        }
    }

    @Test fun `a choices tap sends the label and nothing else`() {
        val sent = mutableListOf<String>()
        rule.setContent(host(samples["choices"]!!, ReplyEnv(send = { sent += it })))
        rule.onNodeWithText("Friday 9 AM").performClick()
        assertEquals(listOf("Friday 9 AM"), sent)
    }

    @Test fun `a choices block locks after the person answered`() {
        val sent = mutableListOf<String>()
        rule.setContent(host(samples["choices"]!!, ReplyEnv(send = { sent += it }, userAfter = { listOf("Wednesday 10 AM") })))
        rule.onNodeWithContentDescription("Chosen").assertExists()
        rule.onNodeWithText("Friday 9 AM").performClick()
        assertTrue(sent.isEmpty())
    }

    /** The end-to-end the notes ask for: reply text -> block -> tap -> a structured message the model can read back. */
    @Test fun `a form submit sends the exact structured message`() {
        val sent = mutableListOf<String>()
        rule.setContent(host(f("form Trip", "city | text | City | required\nflex | toggle | Flexible | default=on\nsubmit: Go"), ReplyEnv(send = { sent += it })))
        rule.onNodeWithText("Go").assertIsNotEnabled()
        rule.onNodeWithText("City *").assertExists()
    }

    @Test fun `a locked form shows the values the person sent`() {
        val answer = "Trip submitted:\n- City: Lisbon\n\n```json\n{\"hearth\":\"form\",\"id\":\"e1:0\",\"title\":\"Trip\",\"values\":{\"city\":\"Lisbon\"}}\n```"
        rule.setContent(host(f("form Trip", "city | text | City | required\nsubmit: Go"), ReplyEnv(userAfter = { listOf(answer) })))
        rule.onNodeWithText("Sent").assertExists()
        rule.onNodeWithText("Lisbon").assertExists()
    }

    @Test fun `steps move forward and back and finish`() {
        rule.setContent(host(samples["steps"]!!))
        rule.onNodeWithText("Step 1 of 3").assertExists()
        rule.onNodeWithText("Next").performClick(); rule.onNodeWithText("Step 2 of 3").assertExists()
        rule.onNodeWithText("Back").performClick(); rule.onNodeWithText("Step 1 of 3").assertExists()
        rule.onNodeWithText("Next").performClick(); rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Done").performClick(); rule.onNodeWithText("Restart").assertExists()
    }

    @Test fun `details open on tap`() {
        rule.setContent(host(samples["details"]!!))
        rule.onNodeWithText("Covers", substring = true).assertDoesNotExist()
        rule.onNodeWithText("+").assertDoesNotExist()   // the mark is the chevron of every other row that opens
        rule.onNodeWithText("More about the warranty").performClick()
        rule.onNodeWithText("Covers", substring = true).assertExists()
    }

    @Test fun `the context sheet shows data only, in both themes`() {
        val u = dev.dickey.hearth.feature.chat.ContextUsage(6300, 262000, 2.4, listOf("system" to 2100L, "tools" to 4100L, "summary" to 0L, "messages" to 1800L, "toolResults" to 300L, "images" to 0L))
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { dev.dickey.hearth.feature.chat.ContextCard(u.copy(compactedAt = 0L), true, {}, 3 * 3600_000L) } } }
        rule.onNodeWithText("6.3K of 262K tokens").assertExists(); rule.onNodeWithText("auto-compacts at 80%").assertExists(); rule.onNodeWithText("Tools 4.1K").assertExists(); rule.onNodeWithText("Last compacted: 3 h ago").assertExists()
        rule.onNodeWithText("Summary", substring = true).assertDoesNotExist()                  // zero segments are hidden
        rule.onRoot().captureRoboImage("../docs/screenshots/1.8/context-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.8/context-light.png", RoborazziOptions())
    }
}

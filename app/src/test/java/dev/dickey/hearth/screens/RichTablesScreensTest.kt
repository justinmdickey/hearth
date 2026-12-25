package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Plain tables and charts with a scale, in both themes and at a large type size (docs/screenshots/1.42.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w420dp-h800dp-xhdpi")
class RichTablesScreensTest {
    @get:Rule val rule = createComposeRule()

    private fun shots(name: String, md: String) {
        var theme by mutableStateOf(ThemeChoice.Dark); var scale by mutableStateOf(1f)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false), LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    Box(Modifier.width(420.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        for ((n, t, s) in listOf(Triple("dark", ThemeChoice.Dark, 1f), Triple("light", ThemeChoice.Light, 1f), Triple("large", ThemeChoice.Dark, 1.3f))) {
            theme = t; scale = s; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.42.0/$name-$n.png")
        }
    }

    @Test fun `rows that do not fit the heading`() {
        shots("table-uneven", "A row with a cell too many:\n\n| Tent | Sleeps | Price |\n|---|---|---|\n| Fern 2 | 2 | $180 |\n| Oak 4 | 4 | $310 | sold out |\n| Moss 1 | 1 |\n\nAnd code with a pipe:\n\n| Do | Type |\n|---|---|\n| Count lines | `cat a.txt | wc -l` |\n| List | `ls` |")
        rule.onNodeWithText("sold out").assertExists()
        rule.onNodeWithText("cat a.txt | wc -l").assertExists()
    }

    @Test fun `quiet bars where they say something`() = shots("table-bars",
        "Where the power goes:\n\n| Room | Share |\n|---|---|\n| Kitchen | 42% |\n| Living room | 23% |\n| Bath | 17% |\n| Hall | 5% |\n\nThe tents:\n\n| Tent | Sleeps | Weight | Price |\n|---|---|---|---|\n| Fern | 2 | light | $180 |\n| Oak | 4 | heavy | $310 |\n| Moss | 1 | light | $95 |\n\nTrips:\n\n| Trip | Year |\n|---|---|\n| Coast | 2021 |\n| Hills | 2023 |\n| Lake | 2024 |")

    @Test fun `a line has a scale that can be read`() {
        shots("chart-line", "```chart line\nunit: °\nref: 20 target\n| Hour | Inside | Outside |\n|---|---|---|\n| 6 AM | 18 | 2 |\n| 9 AM | 19.5 | 4 |\n| 12 PM | 21 | 8 |\n| 3 PM | 21.5 | 9 |\n| 6 PM | 20.5 | 5 |\n| 9 PM | 20 | -1 |\n```\n\n```chart line\nunit: GB\n| Day | Used |\n|---|---|\n| Monday morning | 12 |\n| Tuesday afternoon | 30 |\n| Wednesday night | 41 |\n```")
        for (t in listOf("-10°", "0°", "10°", "20°", "30°", "60 GB")) rule.onNodeWithText(t).assertExists()
        rule.onNodeWithContentDescription("Line chart. Inside, Outside. 6 AM 18 · 2°", substring = true).assertExists()
    }

    @Test fun `a line far from zero starts under its smallest value`() {
        shots("chart-level", "```chart line\nunit: kg\nref: 80 goal\n| Week | Weight |\n|---|---|\n| 1 | 82.4 |\n| 2 | 82.0 |\n| 3 | 82.1 |\n| 4 | 81.6 |\n| 5 | 81.3 |\n| 6 | 80.9 |\n```\n\n```chart line\nunit: bpm\n| Month | Resting heart rate |\n|---|---|\n| Sep | 61 |\n| Oct | 60 |\n| Nov | 60 |\n| Dec | 58 |\n```\n\n```chart line\nunit: kg\n| Day | Weight |\n|---|---|\n| Mon | 80.0 |\n| Tue | 80.1 |\n| Wed | 80.0 |\n```")
        for (t in listOf("79 kg", "57 bpm", "79.5 kg")) rule.onNodeWithText(t).assertExists()
    }

    @Test fun `piles and groups name their series`() = shots("chart-bars",
        "```chart bar stacked\nunit: %\n| Month | Solar power | Wind power | Water power | From the grid |\n|---|---|---|---|---|\n| Oct | 30 | 10 | 10 | 50 |\n| Nov | 22 | 21 | 10 | 47 |\n| Dec | 15 | 28 | 10 | 47 |\n```\n\n```chart bar\nunit: MWh\n| Month | Solar | Wind | Grid |\n|---|---|---|---|\n| Oct | 30 | 20 | 50 |\n| Nov | 22 | 31 | 47 |\n| Dec | 15 | 38 | 47 |\n```")
}

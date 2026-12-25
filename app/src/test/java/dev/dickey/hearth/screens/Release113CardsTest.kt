package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.KvLayout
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

/** GitHub issue #3: long values must not squeeze labels into one letter per line, in any rich component, at 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Release113CardsTest {
    @get:Rule val rule = createComposeRule()

    private val long = "Debian 13, vLLM / SGLang / llama.cpp / Ollama, with a long extra note that wraps"
    private fun ui(json: String) = "```ui\n$json\n```"

    private val kv = ui("""{"type":"card","title":"Hardware","children":[{"type":"pairs","items":[
        {"label":"Software","value":"$long"},{"label":"Roadmap","value":"$long"},{"label":"Clustering","value":"$long"},{"label":"CPU","value":"8 cores"},{"label":"Disk","value":"2 TB"}],
        "total":{"label":"Everything together","value":"$long"}}]}""")
    private val meter = ui("""{"type":"card","children":[{"type":"meter","label":"Backup drive free space on the media server","value":82,"unit":"% of a very long total capacity label"}]}""")
    private val stat = ui("""{"type":"grid","children":[{"type":"stat","label":"Throughput on the largest machine","value":"1.4 GB/s sustained","delta":"up from a very long previous figure","trend":"up"},{"type":"stat","label":"Load","value":"1.4"}]}""")
    private val notice = ui("""{"type":"notice","level":"warning","title":"Certificates expire in a very long time frame indeed","text":"$long"}""")
    private val timeline = ui("""{"type":"timeline","events":[{"when":"Mon 9:00","title":"$long","detail":"$long"},{"when":"Tue","title":"Short"}]}""")
    private val table = ui("""{"type":"table","columns":["Name","Notes","Size"],"rows":[["Photos library","$long","8 GB"],["Media","$long","6 GB"]]}""")
    private val chart = ui("""{"type":"chart","kind":"bar","labels":["Monday morning","Tuesday afternoon","Wednesday night"],"series":[{"name":"A long series name for the legend","values":[1,2,3]}]}""")
    private val all = listOf(kv, meter, stat, notice, timeline, table, chart).joinToString("\n\n")

    private fun draw(md: String, theme: ThemeChoice = ThemeChoice.Dark, w: Int = 360) {
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Column(Modifier.width(w.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun `a short label and a short value sit on one line, value on the right`() {
        val p = KvLayout.plan(300, 12, 40, 60, 80, 40)
        assertEquals(KvLayout.Mode.Inline, p.mode)
    }

    @Test fun `a short value stays at the right edge and a long label wraps beside it`() {
        assertEquals(KvLayout.Plan(KvLayout.Mode.Inline, 208, 80), KvLayout.plan(300, 12, 70, 260, 80, 40))
        assertEquals("a label whose longest word has no room there", KvLayout.Mode.Stacked, KvLayout.plan(300, 12, 220, 260, 80, 40).mode)
    }

    @Test fun `a long value keeps the label whole and wraps beside it`() {
        val p = KvLayout.plan(300, 12, 70, 70, 500, 60)
        assertEquals(KvLayout.Mode.Beside, p.mode)
        assertTrue("label keeps its longest word", p.labelW >= 70)
        assertEquals(300 - 12 - p.labelW, p.valueW)
    }

    @Test fun `a long label never squeezes the value below a third of the row`() {
        val p = KvLayout.plan(300, 12, 200, 400, 500, 60)
        assertEquals(KvLayout.Mode.Stacked, p.mode)
    }

    @Test fun `the label is never narrower than its longest word`() {
        for (lmin in listOf(20, 60, 100, 118)) for (vmax in listOf(50, 200, 1000)) {
            val p = KvLayout.plan(300, 12, lmin, lmin + 30, vmax, 40)
            if (p.mode == KvLayout.Mode.Beside) assertTrue(p.labelW >= lmin)
        }
    }

    @Test fun `labels stay whole words at 360 dp`() {
        draw(kv)
        // One node per label: a label broken per character would still be one node, so measure: a whole word is far wider than tall.
        for (l in listOf("Software", "Roadmap", "Clustering")) {
            val b = rule.onNodeWithText(l).getBoundsInRoot()
            assertTrue("$l is wide enough to be on one line (${b.right - b.left})", (b.right - b.left) > 40.dp)
            assertTrue("$l is one line (${b.bottom - b.top})", (b.bottom - b.top) < 28.dp)
        }
    }

    @Test fun `every rich component draws with long values at 360 dp`() {
        draw(all); rule.onNodeWithText("Hardware").assertExists()
        rule.onNodeWithText("Short").assertExists()
    }

    @Test fun `narrow phone 320 dp`() { draw(all, w = 320); rule.onNodeWithText("Hardware").assertExists() }

    /** docs/screenshots/1.13 (generic names). Run with recordRoborazziDebug. */
    @Test fun `screenshots`() {
        var theme by androidx.compose.runtime.mutableStateOf(ThemeChoice.Dark)
        var md by androidx.compose.runtime.mutableStateOf(kv)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).requiredHeight(780.dp).background(Hearth.colors.background).padding(16.dp)) { Column { MarkdownText(md, false) } }
                }
            }
        }
        val groups = mapOf("a" to listOf(kv, meter), "b" to listOf(stat, notice, timeline), "c" to listOf(table, chart))
        for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) for ((k, g) in groups) {
            theme = t; md = g.joinToString("\n\n"); rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.13/cards-long-values-$k-${t.name.lowercase()}-360.png", RoborazziOptions())
        }
    }
}

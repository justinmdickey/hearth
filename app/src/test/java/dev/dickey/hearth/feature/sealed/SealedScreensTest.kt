package dev.dickey.hearth.feature.sealed

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.reply.MemoryBlockStore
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
import java.io.File

/** Pages in a reply and the seal test. The page itself is a picture made ahead from src/test/resources/sealed/loan.html in the app's frame: no web view runs in a unit test. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class SealedScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val loan = File("src/test/resources/sealed/loan.html").readText()
    private val frame = PageFrame.read(File("src/main/assets/sealed/frame.json").readText())!!
    private val pages = ArrayList<PicturePage>()

    private inner class PicturePage(ctx: Context, dark: Boolean, val msg: (PageMsg) -> Unit, val end: (PageEnd) -> Unit) : RunningPage {
        private val bitmap = BitmapFactory.decodeFile("src/test/resources/sealed/loan-${if (dark) "dark" else "light"}.png")
        override val view = View(ctx).apply { background = BitmapDrawable(ctx.resources, bitmap) }
        override fun tell(text: String) = true
        override fun awake(on: Boolean) {}
        override fun picture(background: Int): Bitmap? = bitmap
        override fun end(kill: Boolean) { (view.parent as? android.view.ViewGroup)?.removeView(view) }
    }

    private fun pool(canSeal: Boolean) = SealedPool(rule.activity, frame, PageMemory(MemoryBlockStore()), canSeal, run = { c, _, _, look, msg, end -> PicturePage(c, look.theme.dark, msg, end).also { pages += it } }, say = {})

    private fun shot(name: String, font: Float = 1f, act: () -> Unit = {}, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, font)) {
                HearthTheme(theme, AccentChoice.Gold) { key(theme) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
            }
        }
        for ((t, label) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
            if (theme != t) { pages.clear(); theme = t }
            settle(); act(); settle()
            rule.onRoot().captureRoboImage("../docs/screenshots/sealed/$name-$label.png", RoborazziOptions())
        }
    }
    private fun settle() { repeat(3) { rule.waitForIdle(); rule.mainClock.advanceTimeBy(500) }; rule.waitForIdle() }

    private val answer = "Over 20 years this is the monthly payment. Move the sliders to try others.\n\n```artifact Loan payment\n$loan\n```\n\nA shorter loan costs more each month and less in all."
    @Composable private fun chat(sealed: Boolean = true, canSeal: Boolean = true, text: String = answer, streaming: Boolean = false) {
        val pool = androidx.compose.runtime.remember { if (sealed) pool(canSeal) else null }
        val state = dev.dickey.hearth.feature.chat.ChatState(attached = true, transcript = dev.dickey.hearth.feature.chat.Transcript(items = listOf(
            dev.dickey.hearth.feature.chat.UserItem("u1", "What would a $240,000 loan cost me a month?"), dev.dickey.hearth.feature.chat.AssistantItem("a1", text, streaming = streaming))))
        ChatContent(null, state, 0L, ComposerState(), ChatActions(header = ChatHeaderUi(id = "c1", title = "Loan")), env = ReplyEnv(sealed = pool))
    }
    private fun drawn(h: Int = 352) = rule.runOnUiThread { pages.toList().forEach { it.msg(PageMsg.Height(h)) } }

    @Test fun page() { shot("page", act = { drawn() }) { chat() }; assertEquals(1, pages.size) }
    @Test fun pageLargeText() = shot("page-large-text", font = 1.6f, act = { drawn(480) }) { chat() }
    @Test fun loading() = shot("loading") { chat() }
    @Test fun writing() = shot("writing", act = { assertEquals("the draft runs while it is written", 1, pages.size); drawn() }) { chat(text = answer.substringBefore("<script>"), streaming = true) }
    @Test fun stopped() = shot("stopped", act = { rule.runOnUiThread { pages.last().end(PageEnd.Broke) } }) { chat() }
    @Test fun refused() { shot("refused") { chat(canSeal = false) }; assertTrue(pages.isEmpty()) }
    @Test fun switchedOff() { shot("off") { chat(sealed = false) }; assertTrue("the card it always was", pages.isEmpty()) }
    @Test fun words() = shot("words") { Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) { WordsCard("Compare 15 and 30 years", {}, {}) } }

    private val about = "Hearth 1.38.0 · WebView 156.0 · Android 17"
    private val good = Way.entries.map { WayResult(it, rang = it != Way.Preconnect, ran = true, out = false) }
    private val strains = Strain.entries.map { StrainResult(it, tried = true, held = true) }
    @Test fun testIdle() = shot("test-idle") { SealTestPage(SealTestState.Idle, about, {}, {}) }
    @Test fun testRunning() = shot("test-running") { SealTestPage(SealTestState.Running(11, 62), about, {}, {}) }
    @Test fun testSealed() = shot("test-sealed") { SealTestPage(SealTestState.Done(SealResult.of(good, strains)), about, {}, {}) }
    @Test fun testSealedLargeText() = shot("test-sealed-large-text", 1.6f) { SealTestPage(SealTestState.Done(SealResult.of(good, strains)), about, {}, {}) }
    @Test fun testOpen() = shot("test-open") { SealTestPage(SealTestState.Done(SealResult.of(good.map { if (it.way == Way.RtcDeep || it.way == Way.Speculation) it.copy(out = true) else it }, strains)), about, {}, {}) }
    @Test fun testUnknown() = shot("test-unknown") { SealTestPage(SealTestState.Done(SealResult.of(good.map { it.copy(rang = false) }, strains)), about, {}, {}) }
    @Test fun testOld() = shot("test-old") { SealTestPage(SealTestState.TooOld, about, {}, {}) }

    @Test fun `the test starts with its button and is one row in Settings`() {
        var started = 0; var opened = 0
        var page by mutableStateOf(true)
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            if (page) SealTestPage(SealTestState.Idle, about, {}, { started++ })
            else dev.dickey.hearth.feature.settings.SettingsContent(dev.dickey.hearth.feature.settings.SettingsUi(dev.dickey.hearth.model.ServerConfig("https://hearth.example.com", "t"), true, dev.dickey.hearth.data.SttConfig(""), dev.dickey.hearth.data.TtsConfig(""), dev.dickey.hearth.feature.settings.NotifyPrefs(), dev.dickey.hearth.data.Appearance(ThemeChoice.Dark, AccentChoice.Gold)), dev.dickey.hearth.feature.settings.SettingsActions(onSeal = { opened++ }))
        } }
        rule.onNodeWithText("Start").performClick(); assertEquals(1, started)
        page = false; rule.waitForIdle()
        rule.onNode(hasText(SealTestText.TITLE)).let { n -> runCatching { rule.onNode(hasScrollAction()).performScrollToNode(hasText(SealTestText.TITLE)) }; n.assertIsDisplayed(); n.performClick() }
        assertEquals(1, opened)
    }
}

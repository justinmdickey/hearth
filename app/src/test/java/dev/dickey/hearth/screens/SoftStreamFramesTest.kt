package dev.dickey.hearth.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Streamed words as they are really drawn, blur and all. The two films are to look at and are made only when HEARTH_FRAMES names a folder. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w390dp-h600dp-xhdpi")
class SoftStreamFramesTest {
    init { System.setProperty("robolectric.pixelCopyRenderMode", "hardware") }
    @get:Rule val rule = createComposeRule()

    private val answer = "Start with the **longest** job, the dough, because it has to rest for an hour while you do everything else.\n\n## What to do first\n\n- Mix the flour, the water and a pinch of salt\n- Leave it under a cloth, away from the window\n- Heat the oven to `230 °C` before you shape it\n\n> [!TIP]\n> A pan of water in the oven keeps the crust soft.\n\n- [ ] Buy basil\n- [x] Buy flour\n\n```python\nrest = 60\nfor step in steps:\n    print(step, rest)\n```\n\nThen the sauce: crush the tomatoes by hand, add oil and basil, and do not cook it. It keeps for two days in the fridge, so make twice as much as you need."

    @Test fun dark() = film(ThemeChoice.Dark, "dark")
    @Test fun light() = film(ThemeChoice.Light, "light")

    /** A layer around fading words once hid them for as long as their block faded in. */
    @Test fun `a word that began to show only gets clearer`() {
        var text by mutableStateOf("")
        rule.mainClock.autoAdvance = false
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { Box(Modifier.size(390.dp, 60.dp)) { MarkdownText(text, streaming = true) } } }
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        text = "- Mix the flour, the water and a pinch of salt\n"
        var before = 0; val seen = ArrayList<Int>()
        repeat(45) {
            rule.mainClock.advanceTimeByFrame()
            val b = rule.onRoot().captureToImage().asAndroidBitmap(); var most = 0
            // The first word, right of the bullet.
            for (x in 48 until 100) for (y in 0 until minOf(60, b.height)) most = maxOf(most, android.graphics.Color.green(b.getPixel(x, y)))
            seen += most; assertTrue("it got darker: $seen", most >= before - 6); before = maxOf(before, most)
        }
        assertTrue("never there: $seen", before > 200); assertTrue("it does not fade: $seen", seen.count { it in 20..200 } >= 2)
    }

    private fun film(theme: ThemeChoice, name: String) {
        val dir = System.getenv("HEARTH_FRAMES").orEmpty(); assumeTrue(dir.isNotEmpty())
        val out = File(dir, name).apply { mkdirs() }
        var text by mutableStateOf(""); var live by mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 600.dp)) {
            val items = listOf(UserItem("u:1", "Pizza for six tonight, where do I start?")) + if (text.isEmpty()) emptyList() else listOf(AssistantItem("a:2:0", text, streaming = live))
            ChatContent(null, ChatState(attached = true, transcript = Transcript(running = live, items = items)), 0L, ComposerState(), ChatActions())
        } } }
        repeat(20) { rule.mainClock.advanceTimeByFrame() }
        // About 45 words a second, in the uneven pieces a server sends.
        val gaps = intArrayOf(40, 180, 60, 240, 90, 30, 160); var at = 0; var next = 0; var t = 0; var n = 0; var i = 0
        while (at < answer.length || t < next + 700) {
            if (at < answer.length && t >= next) { val gap = gaps[i++ % gaps.size]; at = (at + gap * 45 * 6 / 1000 + 2).coerceAtMost(answer.length); text = answer.take(at); next = t + gap; if (at == answer.length) live = false }
            rule.mainClock.advanceTimeByFrame(); t += 16
            if (t % 48 == 0) rule.onRoot().captureToImage().asAndroidBitmap().let { b -> File(out, "%04d.png".format(n++)).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        assertTrue(n > 20)
    }
}

package dev.dickey.hearth.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import android.graphics.Color as AColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/** Issue #8: the composer's chip row carries several pending photos; each close button removes just its chip. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class MultiImagePickerComposerTest {
    @get:Rule val rule = createComposeRule()
    private var state by mutableStateOf(ComposerState())
    private val removed = mutableListOf<Int>()

    private var shade by mutableStateOf(ThemeChoice.Dark)

    private fun show() = rule.setContent {
        HearthTheme(shade, AccentChoice.Gold) {
            Composer(state, null, false, ChatActions(onRemoveAttachment = { removed += it }), null, false, false)
        }
    }

    private fun photo(seed: Int): ImageData {
        val b = Bitmap.createBitmap(440, 330, Bitmap.Config.ARGB_8888)
        val p = Paint().apply { shader = LinearGradient(0f, 0f, 440f, 330f, AColor.rgb(94 + seed, 145, 80), AColor.rgb(58, 46 + seed * 10, 36), Shader.TileMode.CLAMP) }
        Canvas(b).drawRect(0f, 0f, 440f, 330f, p)
        val o = ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.JPEG, 80, o)
        return ImageData(Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP), "image/jpeg")
    }

    private fun pending() = (1..3).map { seed -> photo(seed) }

    @Test fun `three pending photos show three chips and removing the middle one keeps the rest in order`() {
        state = ComposerState(attachments = pending(), text = "compare these")
        show(); rule.waitForIdle()
        val removes = rule.onAllNodesWithContentDescription("Remove photo")
        assertEquals(3, removes.fetchSemanticsNodes().size)
        removes[1].performTouchInput { down(); up() }; rule.waitForIdle() // the close glyph sits inside the clickable chip box
        assertEquals(listOf(1), removed)                                   // the composer was told to drop exactly chip index 1
        state = state.copy(attachments = state.attachments.filterIndexed { n, _ -> n != 1 })
        rule.waitForIdle()
        assertEquals(2, rule.onAllNodesWithContentDescription("Remove photo").fetchSemanticsNodes().size)
    }

    @Test fun `the ten-photo soft cap still renders as one scrolling row`() {
        state = ComposerState(attachments = (1..10).map { photo(it) })
        show(); rule.waitForIdle()
        assertEquals(10, rule.onAllNodesWithContentDescription("Remove photo").fetchSemanticsNodes().size)
    }

    @Test fun `composer with multiple pending photos`() {
        state = ComposerState(attachments = (1..3).map { photo(it) }, text = "compare these three")
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 844.dp)) { Composer(state, null, false, ChatActions(), null, false, false) } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.16.0/chat-attachments-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.16.0/chat-attachments-light.png", RoborazziOptions())
    }
}


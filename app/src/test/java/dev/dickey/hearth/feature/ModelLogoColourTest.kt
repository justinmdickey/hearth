package dev.dickey.hearth.feature

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.dickey.hearth.ui.components.ModelFamily
import dev.dickey.hearth.ui.components.ModelLogos
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.hearthColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Claude logo is drawn in Claude's own colour, readable in both themes; every other family keeps the colour it is given. Pure. */
class ModelLogoColourTest {
    private fun contrast(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }

    @Test fun `Claude is terracotta on dark and a deeper terracotta on light`() {
        assertEquals(Color(0xFFD97757), ModelLogos.tint(ModelFamily.Claude, Color.Gray, dark = true))
        assertEquals(ModelLogos.CLAUDE_ON_LIGHT, ModelLogos.tint(ModelFamily.Claude, Color.Gray, dark = false))
    }

    @Test fun `it stands out on every surface it is drawn on, in both themes`() {
        // An icon needs 3:1 against what is behind it: the page, a row, a raised card, and the chip's track.
        for (dark in listOf(true, false)) {
            val c = hearthColors(dark, AccentChoice.Gold)
            val logo = ModelLogos.tint(ModelFamily.Claude, c.textSecondary, dark)
            for ((name, bg) in listOf("background" to c.background, "surface" to c.surface, "raised" to c.raised, "track" to c.track))
                assertTrue("${if (dark) "dark" else "light"} $name: ${contrast(logo, bg)}", contrast(logo, bg) >= 3f)
        }
    }

    @Test fun `an unavailable row has it faded, still in its own hue`() {
        val muted = ModelLogos.tint(ModelFamily.Claude, Color.Gray, dark = true, muted = true)
        assertEquals(ModelLogos.CLAUDE.copy(alpha = 0.45f), muted)
        assertTrue(muted.alpha < 0.5f)
    }

    @Test fun `every other family keeps the colour it is given`() {
        for (f in ModelFamily.values().filter { it != ModelFamily.Claude }) for (dark in listOf(true, false)) {
            assertEquals(f.name, Color.Gray, ModelLogos.tint(f, Color.Gray, dark))
            assertEquals(f.name, Color.Gray, ModelLogos.tint(f, Color.Gray, dark, muted = true))
        }
    }
}

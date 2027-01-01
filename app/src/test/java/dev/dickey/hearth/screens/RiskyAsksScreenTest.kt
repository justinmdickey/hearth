package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.profiles.RiskyAsks
import dev.dickey.hearth.feature.profiles.RiskyAsksRow
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Profile › Permissions: the "Ask before risky commands" switch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class RiskyAsksScreenTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)

    @Test fun `switch shows the profile's value and sends the new one`() {
        var on by mutableStateOf(true)
        val sent = mutableListOf<Boolean>()
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 200.dp).background(Hearth.colors.background)) {
                    Column { SettingsSection("Permissions") { RiskyAsksRow(on) { v -> sent += v; on = v } } }
                }
            }
        }
        rule.onNodeWithText(RiskyAsks.SECOND).assertExists()
        val toggle = rule.onNode(isToggleable())
        toggle.assertIsOn()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.48.0/risky-asks-on-dark.png", RoborazziOptions())
        rule.onNodeWithText(RiskyAsks.TITLE).performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), sent)
        toggle.assertIsOff()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.48.0/risky-asks-off-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.48.0/risky-asks-off-light.png", RoborazziOptions())
    }
}

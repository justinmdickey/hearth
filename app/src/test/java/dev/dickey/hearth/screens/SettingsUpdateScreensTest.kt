package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.SettingsUi
import dev.dickey.hearth.feature.settings.UpdateSection
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.update.ReleaseInfo
import dev.dickey.hearth.update.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.28.1: the app update at the bottom of Settings, every state, both themes. There is no separate Updates page any more. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class SettingsUpdateScreensTest {
    @get:Rule val rule = createComposeRule()

    private val rel = ReleaseInfo("v1.5.0", "1.5.0", 5, "hearth-1.5.0.apk", "u", 8_400_000, "s", null, "Faster chat start.\nFixes a crash when the phone rotates.\n\n---\nsha256: abc")
    private var checks = 0; private var installs = 0; private var allows = 0; private var confirms = 0

    private fun shot(name: String, height: Int = 330, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background)) { content() }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/$name-light.png", RoborazziOptions())
    }
    private fun section(name: String, state: UpdateState, height: Int = 330) = shot(name, height) {
        Column { UpdateSection(state, "1.4.0", { checks++ }, { installs++ }, { allows++ }, { confirms++ }) }
    }

    @Test fun upToDate() {
        section("update-current", UpdateState.UpToDate(0))
        rule.onNodeWithText("Installed version").assertIsDisplayed()
        rule.onNodeWithText("1.4.0").assertIsDisplayed()
        rule.onNodeWithText("Up to date").assertIsDisplayed()
        rule.onNodeWithText("Check again").performClick()
        assertEquals(1, checks)
    }

    @Test fun checking() {
        section("update-checking", UpdateState.Checking)
        rule.onNodeWithText("Checking for updates…").assertIsDisplayed()
        rule.onAllNodesWithText("Update").assertCountEquals(0)
    }

    @Test fun offline() {
        section("update-offline", UpdateState.Failed("Can't reach GitHub. Check that you are online."))
        rule.onNodeWithText("Can't reach GitHub. Check that you are online.").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick()
        assertEquals("a failed check is checked again", 1, checks); assertEquals(0, installs)
    }

    @Test fun failedDownload() {
        section("update-failed", UpdateState.Failed("The download did not match its checksum. Nothing was installed.", rel))
        rule.onNodeWithText("Try again").performClick()
        assertEquals("a failed update is tried again", 1, installs); assertEquals(0, checks)
    }

    @Test fun available() {
        section("update-available", UpdateState.Available(rel), 400)
        rule.onNodeWithText("Version 1.5.0 is available").assertIsDisplayed()
        rule.onNodeWithText("Faster chat start.\nFixes a crash when the phone rotates.").assertIsDisplayed()
        // One button does the whole update.
        rule.onNodeWithText("Update").performClick()
        assertEquals(1, installs)
        rule.onAllNodesWithText("Download and install").assertCountEquals(0)
    }

    @Test fun downloading() {
        section("update-downloading", UpdateState.Downloading(rel, 3_100_000, 8_400_000))
        rule.onNodeWithText("Downloading 1.5.0 · 36%").assertIsDisplayed()
        rule.onAllNodesWithText("Update").assertCountEquals(0)
    }

    @Test fun readyToInstall() {
        section("update-ready", UpdateState.AwaitingConfirmation(rel))
        rule.onNodeWithText("Version 1.5.0 is ready. Android asks once before it installs.").assertIsDisplayed()
        rule.onNodeWithText("Install now").performClick()
        assertEquals(1, confirms)
    }

    @Test fun openingInstaller() {
        section("update-installing", UpdateState.Installing(rel))
        rule.onNodeWithText("Version 1.5.0 is downloaded and checked. Opening the installer…").assertIsDisplayed()
    }

    @Test fun installPermissionMissing() {
        section("update-permission", UpdateState.NeedsInstallPermission(rel), 400)
        rule.onNodeWithText("Allow installs").performClick()
        assertEquals(1, allows)
        rule.onNodeWithText("Install 1.5.0").performClick()
        assertEquals(1, installs)
    }

    @Test fun debugBuild() {
        section("update-off", UpdateState.Disabled)
        rule.onNodeWithText("Updates are off in debug builds.").assertIsDisplayed()
    }

    @Test fun settingsEndsWithTheUpdate_andHasNoUpdatesRow() {
        val ui = SettingsUi(ServerConfig("https://hearth.example.com", "t"), true, SttConfig("https://speech.example.com/v1"), TtsConfig("https://speech.example.com/v1"), NotifyPrefs(), Appearance(ThemeChoice.Dark, AccentChoice.Gold),
            update = UpdateState.Available(rel), version = "1.4.0")
        // The whole page, scrolled to its end: the update is the last thing on it.
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 760.dp).background(Hearth.colors.background)) { SettingsContent(ui, SettingsActions(onUpdateInstall = { installs++ })) }
            }
        }
        rule.onAllNodesWithText("Updates").assertCountEquals(0)
        rule.onNodeWithText("Licenses").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Update").performScrollTo()
        rule.onNodeWithText("Version 1.5.0 is available").assertIsDisplayed()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/settings-update-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/settings-update-light.png", RoborazziOptions())
        rule.onNodeWithText("Update").performClick()
        assertEquals(1, installs)
    }
}

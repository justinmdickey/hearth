package dev.dickey.hearth.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.AccessState
import dev.dickey.hearth.feature.profiles.AccessActions
import dev.dickey.hearth.feature.profiles.AccessSections
import dev.dickey.hearth.feature.profiles.ClaudeAccountContent
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/** Projects, part 7 on screen: "Models and logins" on the profile page, and the Claude page. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
class AccessScreensTest {
    @get:Rule val rule = createComposeRule()
    private val fake = FakeProjects()
    private val utc = ZoneId.of("UTC")
    private val now = 1_798_003_600_000L
    private val day = 86_400_000L
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun show(height: Int = 760, width: Int = 360, scale: Float = 1f, content: @Composable () -> Unit) {
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(3f, scale)) {
                    Box(Modifier.size(width.dp, height.dp).background(Hearth.colors.background)) { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }
                }
            }
        }
    }
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-light.png", RoborazziOptions())
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun gone(text: String) = assertEquals("\"$text\" should not be on screen", 0, rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size)

    private val limits = buildJsonObject { put("fiveHour", fake.window(18, now + 2 * 3_600_000)); put("weekly", fake.window(62, now + 2 * day)); put("at", now) }
    private fun claude(enabled: Boolean = true, status: String = "ready", account: JsonObject? = fake.account(limits = limits), signIn: String? = null) = fake.provider("claude-code", "Claude", "claude", enabled, status, null, 4, account = account, signIn = signIn)
    private fun personal() = ProjectParse.access(fake.accessOf("personal", listOf(claude(), fake.provider("llm-collective", "LLM Collective", "builtin"), fake.provider("mine", "Example AI", models = 41, keyHint = "sk-…a1b2")),
        listOf(fake.login("github", "GitHub", "signed_in", "sam"), fake.login("forgejo", "Forgejo", "not_set", message = "Not set up. It is added on the server, in this profile\u2019s secrets file."))))
    private fun work() = ProjectParse.access(fake.accessOf("work", listOf(claude(enabled = false), fake.provider("llm-collective", "LLM Collective", "builtin"), fake.provider("mine", "Example AI", enabled = false, models = 41, keyHint = "sk-…a1b2"),
        fake.provider("nokey", "Keyless", "builtin", status = "no_key", models = 0), fake.provider("down", "Faraway", status = "unreachable"), fake.provider("gone", "Not here", enabled = false, status = "unavailable", message = "Not installed on the server")),
        listOf(fake.login("github", "GitHub", "error")), blocked = true))

    @Test fun `section - every provider on, logins under it`() {
        var did = ""
        show { AccessSections(AccessState(personal()), "Personal", "Local A", "Server default", now, AccessActions(onDefault = { did = "default" }, onThinking = { did = "thinking" }, onOpen = { did = "open:" + it.id }, onSwitch = { p, v -> did = "${p.id}=$v" }, onAdd = { did = "add" }), utc) }
        rule.onNodeWithText("Signed in · one account for every profile").assertIsDisplayed()
        rule.onNodeWithContentDescription("Use Claude in Personal").assertIsOn().performClick(); assertEquals("claude-code=false", did)
        rule.onNodeWithContentDescription("Claude. Signed in, one account for every profile. Opens details.").performClick(); assertEquals("open:claude-code", did)
        rule.onNodeWithText("New chats start with").performClick(); assertEquals("default", did)
        rule.onNodeWithText("Add a provider").performClick(); assertEquals("add", did)
        gone("Pick another.")
        shoot("access-personal")
        rule.onNodeWithText("Forgejo").performClick()
        rule.onNodeWithText("Not set up. It is added on the server, in this profile\u2019s secrets file.").assertIsDisplayed()
    }

    @Test fun `section - Work with things off, missing and not answering, and a default that is switched off`() {
        show(height = 900) { AccessSections(AccessState(work()), "Work", "Claude Sonnet", null, now, AccessActions(), utc) }
        rule.onNodeWithText("Claude Sonnet is switched off. Pick another.").assertIsDisplayed()
        assertEquals(2, rule.onAllNodes(hasText("Off in Work")).fetchSemanticsNodes().size)
        rule.onNodeWithText("No key saved").assertIsDisplayed(); rule.onNodeWithText("Not answering right now").assertIsDisplayed()
        rule.onNodeWithContentDescription("Use Example AI in Work").assertIsOff()
        rule.onNodeWithText("Not working").assertIsDisplayed()
        shoot("access-work")
    }

    @Test fun `section - a switch on its way shows where it is going, and a refusal is said`() {
        show { AccessSections(AccessState(personal(), moving = mapOf("mine" to false), problem = "Couldn\u2019t change the switch: no connection. It is as it was."), "Personal", "Local A", null, now, AccessActions(), utc) }
        rule.onNodeWithContentDescription("Use Example AI in Personal").assertIsOff()
        rule.onNodeWithText("Couldn\u2019t change the switch: no connection. It is as it was.").assertIsDisplayed()
    }

    @Test fun `section - loading, and could not load`() {
        var retried = 0
        show { AccessSections(AccessState(null, loading = false, problem = "Couldn\u2019t load the switches: no connection."), "Personal", "Server default", null, now, AccessActions(onRetry = { retried++ }), utc) }
        rule.onNodeWithText("Try again").performClick(); assertEquals(1, retried)
        shoot("access-not-loaded")
    }

    @Test fun `section - large font on a small phone`() {
        show(height = 640, width = 320, scale = 1.8f) { AccessSections(AccessState(work()), "Work", "Claude Sonnet", null, now, AccessActions(), utc) }
        shoot("access-large-font")
    }

    @Test fun `Claude page - signed in, with limits`() {
        var set: Boolean? = null
        val p = personal().providers.first()
        show { Box(Modifier.size(360.dp, 760.dp)) { ClaudeAccountContent(p, true, "Personal", now, null, { set = it }, utc) } }
        rule.onNodeWithText("Team plan").assertIsDisplayed()
        rule.onNodeWithContentDescription("This week, 62 percent used, starts again Friday at 5:26 AM").assertIsDisplayed()
        rule.onNodeWithText("Use in Personal").performClick(); assertEquals(false, set)
        shoot("claude-account")
    }

    @Test fun `Claude page - not signed in says where to sign in, and shows no limits`() {
        val p = ProjectParse.access(fake.accessOf("work", listOf(claude(status = "not_signed_in", account = fake.account(signedIn = false, plan = null), signIn = "Sign in once on the server. It can\u2019t be done from the phone.")))).providers.single()
        show { Box(Modifier.size(360.dp, 760.dp)) { ClaudeAccountContent(p, true, "Work", now, null, {}, utc) } }
        rule.onNodeWithText("Not signed in").assertIsDisplayed()
        rule.onNodeWithText("Sign in once on the server. It can\u2019t be done from the phone.").assertIsDisplayed()
        gone("LIMITS"); gone("Signed in")
        shoot("claude-not-signed-in")
    }

    // Adding a provider: the fields are on the page, and a refusal keeps what was typed.
    private val typed = dev.dickey.hearth.feature.profiles.ProviderAddUi("Corner box", "https://example.com/v1", "k-invented-1234")
    @Composable private fun AddPage(ui: dev.dickey.hearth.feature.profiles.ProviderAddUi, onAdd: () -> Unit = {}) = dev.dickey.hearth.feature.profiles.ProviderAddContent(ui, {}, {}, {}, onAdd)

    @Test fun `add a provider - empty, the button waits for a name and an address`() {
        var added = 0
        show(height = 560) { AddPage(dev.dickey.hearth.feature.profiles.ProviderAddUi()) { added++ } }
        rule.onNodeWithText("Any service that speaks the OpenAI format: OpenAI, OpenRouter, or your own.").assertIsDisplayed()
        rule.onNodeWithText("The key is kept on the server and never shown again.").assertIsDisplayed()
        rule.onNodeWithText("Needs a name and an http(s) address").assertIsDisplayed()
        rule.onNodeWithText("Add provider").performClick(); assertEquals("nothing is asked before the fields are filled", 0, added)
        shoot("provider-add")
    }

    @Test fun `add a provider - filled, the key is covered and the button works`() {
        var added = 0
        show(height = 560) { AddPage(typed) { added++ } }
        // Covered: the field is a password field while it is not being typed in (the picture shows dots).
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Password)).assertExists()
        gone("Needs a name and an http(s) address")
        rule.onNodeWithText("Add provider").performClick(); assertEquals(1, added)
        shoot("provider-add-filled")
    }

    @Test fun `add a provider - checking says what it waits for`() {
        var added = 0
        show(height = 560) { AddPage(typed.copy(busy = true)) { added++ } }
        rule.onNodeWithText("Asking Corner box for its list of models. This can take 15 seconds.").assertIsDisplayed()
        rule.onNodeWithText("Checking the key\u2026").performClick(); assertEquals("not asked twice", 0, added)
        shoot("provider-checking")
    }

    @Test fun `add a provider - key refused keeps the fields and says nothing was added`() {
        show(height = 560) { AddPage(typed.copy(keyWrong = true, problem = "Corner box didn\u2019t accept this key. Check it and paste it again. Nothing was added.")) }
        rule.onNodeWithText("Corner box didn\u2019t accept this key. Check it and paste it again. Nothing was added.").assertIsDisplayed()
        rule.onNodeWithText("Corner box").assertIsDisplayed(); rule.onNodeWithText("https://example.com/v1").assertIsDisplayed()
        rule.onNodeWithText("Add provider").assertIsDisplayed()
        shoot("provider-key-rejected")
    }

    @Test fun `add a provider - nothing answered at the address`() {
        show(height = 560) { AddPage(typed.copy(addressWrong = true, problem = "Nothing answered at that address. Check it, or try again when the service is up. Nothing was added.")) }
        rule.onNodeWithText("Nothing answered at that address. Check it, or try again when the service is up. Nothing was added.").assertIsDisplayed()
        shoot("provider-unreachable")
    }

    @Test fun `add a provider - large font`() {
        show(height = 760, scale = 1.8f) { AddPage(typed.copy(keyWrong = true, problem = "Corner box didn\u2019t accept this key. Check it and paste it again. Nothing was added.")) }
        rule.onNodeWithText("Add provider").assertExists()
        shoot("provider-key-rejected-large-font")
    }
}

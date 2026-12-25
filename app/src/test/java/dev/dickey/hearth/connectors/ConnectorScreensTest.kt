package dev.dickey.hearth.connectors

import dev.dickey.hearth.picks.patient
import dev.dickey.hearth.feature.inbox.LocalTapClock
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ConnectorsState
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.chat.ApprovalCardView
import dev.dickey.hearth.feature.inbox.InboxActions
import dev.dickey.hearth.feature.inbox.InboxScreen
import dev.dickey.hearth.feature.profiles.ClaudeAccountContent
import dev.dickey.hearth.feature.profiles.ConnectorActions
import dev.dickey.hearth.feature.profiles.ConnectorContent
import dev.dickey.hearth.feature.profiles.ConnectorFix
import dev.dickey.hearth.feature.profiles.ConnectorListActions
import dev.dickey.hearth.feature.profiles.ConnectorsContent
import dev.dickey.hearth.feature.profiles.ModelPickerContent
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.model.AccountConnector
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.model.ConnectorAsk
import dev.dickey.hearth.model.ConnectorList
import dev.dickey.hearth.model.ConnectorState
import dev.dickey.hearth.model.ConnectorTool
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The connector pages, the card of a connector's tool and where they are reached, in both themes. Invented connectors only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ConnectorScreensTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)

    private fun show(font: Float = 1f, pad: Int = 0, content: @Composable () -> Unit) = rule.setContent {
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalTapClock provides patient(), LocalDensity provides Density(LocalDensity.current.density, font)) { Box(Modifier.fillMaxSize().background(Hearth.colors.background).padding(pad.dp)) { content() } } }
    }
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/connectors/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun gone(text: String) = assertEquals("\"$text\" is not shown", 0, rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size)

    private fun c(name: String, state: ConnectorState = ConnectorState.Ready, on: Boolean = state != ConnectorState.Off, message: String? = null, tools: List<ConnectorTool>? = null, signIn: Boolean = state == ConnectorState.NeedsSignIn) =
        AccountConnector(name.replace(' ', '_'), name, state, on, message, tools?.size ?: 4, signIn, tools)
    private val many = listOf("Example Mail", "Example Notes", "Example Files", "Example Tickets", "Example Music").map { c(it) } +
        c("Example Calendar", ConnectorState.NeedsSignIn) + c("Example Chat", ConnectorState.NotAnswering) + c("Example Payroll", ConnectorState.Blocked) + c("Example Maps", ConnectorState.Connecting) +
        listOf("Sample Wiki", "Sample Forms", "Sample Boards", "Sample Travel", "Sample Recipes", "Sample Books", "Sample Weather and Long Range Forecasts").map { c(it, ConnectorState.Off) }
    private fun st(l: List<AccountConnector> = many, live: Boolean = true) = ConnectorsState(ConnectorList(true, checkedAt = 1, connectors = l), live = live, offline = !live)
    private val tools = listOf(
        ConnectorTool("search_messages", readOnly = true, asks = false), ConnectorTool("read_message", readOnly = true, asks = false), ConnectorTool("list_folders", readOnly = true, asks = false),
        ConnectorTool("create_draft", asks = false, always = true, canAlways = true), ConnectorTool("send_message", canAlways = true), ConnectorTool("delete_message", destructive = true))

    @Test fun `sixteen connectors, the ones that work first`() {
        var opened = ""; var switched: Pair<String, Boolean>? = null
        show { ConnectorsContent(st(), "Work", ConnectorListActions(onOpen = { opened = it.name }, onSwitch = { c, v -> switched = c.name to v })) }
        rule.onNodeWithContentDescription("Use Example Files in Work").assertHeightIsAtLeast(48.dp).performClick(); assertEquals("Example Files" to false, switched)
        rule.onNodeWithText("1 needs a sign-in").performScrollTo().performClick()
        rule.onNodeWithContentDescription("Example Calendar. Needs a sign-in. Opens details.").performScrollTo().performClick(); assertEquals("Example Calendar", opened)
        shoot("list")
        rule.onNodeWithContentDescription("Use Sample Wiki in Work").performScrollTo(); shoot("list-end")
    }

    private fun real() = (1..5).map { c("Example Service $it") } + c("Sample Chat", ConnectorState.NotAnswering) + (6..14).map { c("Example Service $it", ConnectorState.Off) } + c("Sample Analytics and Quarterly Business Reporting Suite", ConnectorState.Off) +
        (1..16).map { c("Sample Planning and Long Range Forecasting Workspace $it", if (it < 3) ConnectorState.NeedsSignIn else ConnectorState.Off, signIn = true) }
    private fun who(on: (String) -> Unit = {}): dev.dickey.hearth.feature.profiles.ProfileUi {
        val l = listOf(Triple("work", "Work", "briefcase"), Triple("personal", "Personal", "home"), Triple("lab", "Homelab", "server")).mapIndexed { i, (id, n, icon) -> dev.dickey.hearth.feature.profiles.ProfileItem(id, n, androidx.compose.ui.graphics.Color(listOf(AccentChoice.Gold, AccentChoice.entries[1], AccentChoice.entries[2])[i].value), 0, icon) }
        return dev.dickey.hearth.feature.profiles.ProfileUi(l[0], l, onSwitch = on)
    }

    @Test fun `thirty-two connectors - the profile and its default first, the sign-ins folded`() {
        var new: Boolean? = null; var use: Boolean? = null
        show { ConnectorsContent(st(real()).let { it.copy(list = it.list!!.copy(newOn = false)) }, "Work", ConnectorListActions(onNew = { new = it }, onUse = { use = it }), who = who()) }
        rule.onNodeWithText("Use connectors in Work").performClick(); assertEquals(false, use)
        rule.onNodeWithContentDescription("Profile: Work").assertExists(); rule.onNodeWithText("New connectors").performClick(); assertEquals(true, new)
        gone("Sample Planning and Long Range Forecasting Workspace 1"); shoot("real")
        rule.onNodeWithText("16 need a sign-in").performScrollTo().assertHeightIsAtLeast(48.dp); shoot("real-folded")
        rule.onNodeWithText("16 need a sign-in").performClick(); rule.onNodeWithText("Sample Planning and Long Range Forecasting Workspace 3").performScrollTo(); shoot("real-open")
        rule.onNodeWithText("16 need a sign-in").performScrollTo().performClick(); gone("Sample Planning and Long Range Forecasting Workspace 1")
    }
    @Test fun `thirty-two connectors in large type`() {
        show(font = 2f) { ConnectorsContent(st(real()).let { it.copy(list = it.list!!.copy(newOn = true)) }, "Work", ConnectorListActions(), who = who()) }
        shoot("real-large"); rule.onNodeWithText("16 need a sign-in").performScrollTo().performClick(); rule.onNodeWithText("Sample Planning and Long Range Forecasting Workspace 1").performScrollTo(); shoot("real-large-open")
    }
    @Test fun `another profile is two taps away`() {
        var went = ""
        show { dev.dickey.hearth.feature.profiles.ProfileChoiceContent(who { went = it }) {} }
        shoot("profiles"); rule.onNodeWithText("Personal").performClick(); assertEquals("personal", went)
    }

    @Test fun `in large type`() { show(font = 2f) { ConnectorsContent(st(), "Work", ConnectorListActions()) }; rule.onNodeWithText("Blocked by your organization").performScrollTo(); shoot("list-large") }

    @Test fun `offline - the last list, and no switch moves`() {
        var switched = 0
        show { ConnectorsContent(st(live = false).copy(problem = "Couldn\u2019t load the connectors: no connection."), "Work", ConnectorListActions(onSwitch = { _, _ -> switched++ })) }
        rule.onNodeWithText("Offline. This is the last list.").assertExists(); gone("Couldn\u2019t load the connectors: no connection.")
        rule.onNodeWithContentDescription("Use Example Files in Work").assertIsNotEnabled().performClick(); assertEquals(0, switched)
        shoot("list-offline")
    }

    @Test fun `a refused switch says why, and an old list says so`() {
        show { ConnectorsContent(st().let { it.copy(list = it.list!!.copy(message = "Claude didn\u2019t answer just now. This list is from before."), problem = "Only a person can do that.") }, "Work", ConnectorListActions()) }
        rule.onNodeWithText("Only a person can do that.").assertExists(); rule.onNodeWithText("Claude didn\u2019t answer just now. This list is from before.").assertExists()
        shoot("list-refused")
    }

    @Test fun `none - the server's reason, and what helps`() {
        var ui by mutableStateOf(ConnectorsState(loading = true)); var fix: ConnectorFix? = null
        fun none(reason: String?, message: String?) = ConnectorsState(ConnectorList(reason == null, reason, message), live = true)
        show { ConnectorsContent(ui, "Personal", ConnectorListActions(onFix = { fix = it }), who = who()) }
        rule.onNodeWithText("Asking Claude…").assertExists(); shoot("empty-asking")
        ui = none("not_signed_in", "Claude isn\u2019t signed in on the server."); rule.onNodeWithText("Open Claude").performClick(); assertEquals(ConnectorFix.Claude, fix); shoot("empty-signed-out")
        ui = none("account_connectors_off", "The Claude account's connectors are switched off for the Personal profile."); rule.onNodeWithText("Turn on").performClick(); assertEquals(ConnectorFix.TurnOn, fix); shoot("empty-off")
        ui = none(null, null); rule.onNodeWithText("No connectors. Add them on claude.ai.").assertExists(); shoot("empty-none")
        ui = ConnectorsState(problem = "Couldn\u2019t load the connectors: no connection.", offline = true); rule.onNodeWithText("Try again").assertIsEnabled(); shoot("empty-offline")
    }

    @Test fun `one connector - each tool that may be has a choice, one that deletes always asks`() {
        val picked = mutableListOf<Pair<String, Boolean>>()
        val mail = c("Example Mail", tools = tools)
        show { ConnectorContent(mail, st(listOf(mail)), "Work", null, ConnectorActions(onAlways = { t, v -> picked += t.name to v })) }
        rule.onNodeWithText("PERMISSIONS").assertExists(); rule.onNodeWithText("RUNS BY ITSELF").assertExists(); rule.onNodeWithText("For Work in Hearth only").assertExists()
        gone("Sign in on claude.ai"); gone("Check again"); shoot("one-ready")
        rule.onNodeWithText("Send message").performClick(); shoot("one-choice"); rule.onAllNodes(hasText("Always allow")).onLast().performClick(); assertEquals(listOf("send_message" to true), picked)
        rule.onNodeWithText("Create draft").performClick(); rule.onAllNodes(hasText("Ask")).onLast().performClick(); assertEquals("create_draft" to false, picked.last())
        rule.onNodeWithText("Create draft").performClick(); rule.onAllNodes(hasText("Always allow")).onLast().performClick(); assertEquals("the same again is not sent", 2, picked.size)
        rule.onNodeWithText("Can delete or overwrite. Always asks.").assertExists().assertHasNoClickAction(); rule.onNodeWithText("Read message").assertHasNoClickAction()
    }

    // ---- the default, and what cannot work

    private fun mine(name: String, state: ConnectorState = ConnectorState.Ready, set: Boolean = false, on: Boolean = state != ConnectorState.Off, blocked: Boolean = state == ConnectorState.Blocked) = c(name, state, on).copy(followsDefault = !set, blocked = blocked)
    private val mixed = listOf(mine("Example Mail", set = true), mine("Example Tickets"), mine("Example Board", ConnectorState.Blocked), mine("Example Chat", ConnectorState.NotAnswering), mine("Example Notes", ConnectorState.Off, set = true), mine("Example Files", ConnectorState.Off, set = true, blocked = true), mine("Example Calendar", ConnectorState.NeedsSignIn))
    private fun list(on: Boolean = true) = st(mixed).let { it.copy(list = it.list!!.copy(newOn = on)) }

    @Test fun `the list says which were set here, and one that is blocked can't be switched on`() {
        val moved = mutableListOf<String>()
        show { ConnectorsContent(list(), "Work", ConnectorListActions(onSwitch = { c, v -> moved += "${c.name} $v" }), who = who()) }
        rule.onNodeWithText("The default for those not set here").assertExists(); rule.onNodeWithText("Ready \u00b7 Set here").assertExists(); rule.onNodeWithText("Off \u00b7 Set here").assertExists(); rule.onNodeWithText("Ready").assertExists()
        rule.onNodeWithContentDescription("Use Example Files in Work").performScrollTo().assertIsNotEnabled().performClick(); rule.onNodeWithContentDescription("Use Example Board in Work").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("Example Board false"), moved)
        rule.onNodeWithText("1 needs a sign-in").performScrollTo().performClick(); rule.onNodeWithText("The default for those not set here").performScrollTo(); shoot("default-list")
    }
    @Test fun `the list with what was set here, in large type`() { show(font = 2f) { ConnectorsContent(list(), "Work", ConnectorListActions(), who = who()) }; rule.onNodeWithText("Blocked by your organization \u00b7 Set here").performScrollTo(); shoot("default-list-large") }

    @Test fun `one that was set here has one way back, and none when it follows, offline or on an older server`() {
        var back = 0; var one by mutableStateOf(mixed[0].copy(tools = tools)); var ui by mutableStateOf(list(on = false)); var can by mutableStateOf(true)
        show { ConnectorContent(one, ui, "Work", null, ConnectorActions(onFollow = if (can) ({ back++; Unit }) else null)) }
        rule.onNodeWithText("Set here").assertExists(); rule.onNodeWithText("The default is off").assertExists(); shoot("default-set-here")
        rule.onNodeWithText("Follow the default").assertHeightIsAtLeast(48.dp).performClick(); assertEquals("no question first", 1, back)
        ui = ui.copy(moving = mapOf(one.id to false)); rule.waitForIdle(); gone("Follow the default")
        ui = list(on = false); can = false; rule.waitForIdle(); gone("Follow the default"); rule.onNodeWithText("Set here").assertExists()
        can = true; ui = ui.copy(live = false, offline = true); rule.waitForIdle(); gone("Follow the default")
        ui = list(on = true); one = one.copy(followsDefault = true); rule.waitForIdle(); gone("Follow the default"); gone("Set here"); rule.onNodeWithText("Follows the default").assertExists(); shoot("default-follows")
    }
    @Test fun `the way back in large type`() { show(font = 2f) { ConnectorContent(mixed[0], list(on = false), "Work", null, ConnectorActions(onFollow = {})) }; rule.onNodeWithText("Follow the default").performScrollTo(); shoot("default-set-here-large") }

    @Test fun `one that is blocked - who can change it, and nothing to press that would not help`() {
        var one by mutableStateOf(mixed[2].copy(tools = tools, message = "The organization does not allow Example Board here. Only its admin can change that on claude.ai."))
        show { ConnectorContent(one, list(), "Work", null, ConnectorActions(onFollow = {})) }
        fun nothing() { for (t in listOf("Sign in on claude.ai", "Check again", "PERMISSIONS", "RUNS BY ITSELF")) gone(t) }
        rule.onNodeWithText("Blocked by your organization").assertExists(); rule.onNodeWithText("Only its admin can change that, on claude.ai.").assertExists(); rule.onNodeWithText("Use in Work").assertIsEnabled(); nothing(); shoot("blocked-on")
        one = mixed[5]; rule.waitForIdle(); rule.onNodeWithText("Blocked by your organization").assertExists(); rule.onNodeWithText("Use in Work").assertIsNotEnabled(); nothing(); shoot("blocked-off")
    }

    @Test fun `one connector, in large type`() { val mail = c("Example Mail", tools = tools); show(font = 2f) { ConnectorContent(mail, st(listOf(mail)), "Work", null, ConnectorActions()) }; rule.onNodeWithText("Create draft").performScrollTo(); shoot("one-large") }

    @Test fun `sign in, then what the check came to`() {
        var signed = 0; var checked = 0
        var cal by mutableStateOf(c("Example Calendar", ConnectorState.NeedsSignIn, message = "Sign in to Example Calendar on claude.ai.", tools = emptyList())); var said by mutableStateOf<String?>(null); var busy by mutableStateOf(emptySet<String>()); var live by mutableStateOf(true)
        show { ConnectorContent(cal, st(listOf(cal), live).copy(busy = busy), "Work", said, ConnectorActions(onSignIn = { signed++ }, onCheck = { checked++ })) }
        rule.onNodeWithText("Sign in on claude.ai").performClick(); rule.onNodeWithText("Check again").performClick(); assertEquals(1 to 1, signed to checked); gone("Sign in to Example Calendar on claude.ai."); shoot("one-sign-in")
        busy = setOf(cal.id); rule.waitForIdle(); gone("Sign in on claude.ai"); shoot("one-busy")
        busy = emptySet(); live = false; rule.waitForIdle(); gone("Sign in on claude.ai"); gone("Check again"); shoot("one-offline")
        live = true; cal = cal.copy(state = ConnectorState.Ready, canSignIn = false, message = null, tools = tools); said = "Example Calendar is ready, with 6 tools."
        rule.onNodeWithText("Example Calendar is ready, with 6 tools.").assertExists(); shoot("one-signed-in")
    }

    // ---- where they are reached

    @Test fun `the Claude page of a profile leads there, and says nothing of it on an older server`() {
        val fake = FakeProjects(); var opened = 0; var go by mutableStateOf<(() -> Unit)?>({ opened++ })
        val p = ProjectParse.access(fake.accessOf("work", listOf(fake.provider("claude-code", "Claude", "claude", account = fake.account())))).providers.single()
        show { ClaudeAccountContent(p, true, "Work", 1_798_003_600_000, null, {}, java.time.ZoneId.of("UTC"), onConnectors = go) }
        rule.onNodeWithText("Connectors").performClick(); assertEquals(1, opened); shoot("claude-page")
        go = null; rule.waitForIdle(); gone("Connectors")
    }

    // ---- the question

    private val ask = ConnectorAsk("Example_Mail", "Example Mail", "send_message", canAlways = true)
    private fun letter(lines: Int) = "Connector: Example Mail\nTool: send_message\n\n{\n  \"to\": \"sam@example.com\",\n  \"body\": \"" + (1..lines).joinToString("\n") { "Line $it of the letter" } + "\"\n}"
    private fun toEnd() { rule.onNodeWithTag("approval-text").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }; rule.waitForIdle() }

    @Test fun `the card - Allow and Always allow both work at once`() {
        var allowed = 0; var always = 0
        var card by mutableStateOf(ApprovalCard("a", "use Example Mail: send_message (Work profile)", letter(30), tool = "send_message", connector = ask))
        show(pad = 16) { ApprovalCardView(card, { allowed++ }, {}, { always++ }) }
        rule.onNodeWithText("Hearth wants to use a connector").assertExists(); rule.onNodeWithText("Example Mail: send message").assertExists()
        rule.onNodeWithText("Always allow").assertIsEnabled().performClick(); rule.onNodeWithText("Allow").assertIsEnabled().performClick(); assertEquals(1 to 1, allowed to always)
        shoot("card-long")
        toEnd(); shoot("card-long-end")
        card = card.copy(busy = true); rule.waitForIdle(); for (b in listOf("Deny", "Always allow", "Allow")) rule.onNodeWithText(b).assertIsNotEnabled()
        card = card.copy(busy = false, status = ApprovalStatus.Allowed); rule.waitForIdle(); gone("Always allow"); shoot("card-allowed")
    }

    @Test fun `the card of a tool that deletes says so and has no Always allow`() {
        show(pad = 16) { ApprovalCardView(ApprovalCard("a", "use Example Files: delete_file (Work profile)", "Connector: Example Files\nTool: delete_file\nThis can delete or overwrite things.\n\n{\n  \"path\": \"notes/draft.md\"\n}", tool = "delete_file", connector = ConnectorAsk("Example_Files", "Example Files", "delete_file", canAlways = true, destructive = true)), {}, {}) }
        rule.onNodeWithText("This can delete or overwrite things").assertExists(); gone("Always allow"); rule.onNodeWithText("Allow").assertIsEnabled(); shoot("card-deletes")
    }

    @Test fun `the card in large type`() { show(font = 2f, pad = 16) { ApprovalCardView(ApprovalCard("a", "use it", letter(1), tool = "send_message", connector = ask), {}, {}) }; rule.onNodeWithText("Always allow").assertExists(); shoot("card-large") }

    @Test fun `the Inbox names the connector, and a tool called bash is not Shell`() {
        fun row(n: Int, tool: String, risk: String, detail: String): JsonObject {
            val o = FakeInbox.approvalRow(FakeInbox.chat("c$n", "Chat about mail $n", "work", "needs_you", "approval", since = 1), "a$n", detail, summary = "use Example Mail: $tool", tool = tool)
            val a = JsonObject(o.obj("approval")!! + parseObject("""{"risk":"$risk","expiresAt":"2099-01-01T00:00:00Z","connector":{"id":"Example_Mail","name":"Example Mail","tool":"$tool","canAlwaysAllow":true}}""")!!)
            return JsonObject(o + ("approval" to a))
        }
        val rows = listOf(row(1, "send_message", "connector", "Connector: Example Mail\nTool: send_message\n\n{}"), row(2, "bash", "connector", "ls"), row(3, "delete_message", "connector_destructive", "Connector: Example Mail\nTool: delete_message\n\n{}"))
        val list = InboxParse.list(FakeInbox().also { it.items["work"] = rows }.list("work"), "work")
        show { InboxScreen(InboxState(available = true, profile = "work", list = list, asked = true), true, emptyList(), 1_798_003_600_000, InboxActions()) }
        rule.onNodeWithText("Connector · Example Mail · send message").assertExists(); rule.onNodeWithText("Connector · Example Mail · bash").assertExists()
        assertEquals("one Allow: the row that names who asks and deletes nothing", 1, rule.onAllNodes(hasText("Allow")).fetchSemanticsNodes().size)
        shoot("inbox")
    }
}

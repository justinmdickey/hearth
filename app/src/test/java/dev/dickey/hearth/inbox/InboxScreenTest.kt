package dev.dickey.hearth.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxRepository
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.inbox.InboxActions
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.InboxScreen
import dev.dickey.hearth.feature.inbox.SnoozeChoices
import dev.dickey.hearth.feature.inbox.drawerInbox
import dev.dickey.hearth.feature.inbox.inboxActions
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.feature.profiles.ProfileSheetContent
import dev.dickey.hearth.feature.profiles.ProfileUi
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerInbox
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.BrainApi
import dev.dickey.hearth.net.BrainException
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The Inbox on screen: what a tap and a swipe do (with the real wiring against the in-memory server), what cannot be done,
 * and the screenshots in both themes. Invented data only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class InboxScreenTest {
    @get:Rule val rule = createComposeRule()

    private val zone = ZoneId.of("America/Chicago")
    private val now = ZonedDateTime.of(2026, 12, 23, 14, 5, 0, 0, zone).toInstant().toEpochMilli()
    private fun ago(min: Int) = now - min * 60_000L

    // ---- the in-memory server and the app's own repository over it
    private val fake = FakeInbox()
    private val server = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (fake.owns(request)) fake.handle(request) else MockResponse.Builder().code(404).build() }
        s.start()
    }
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient()
    private fun repo(holdMs: Long = 300): InboxRepository {
        val brain = BrainApi(http, { "personal" }) { cfg }
        val info = ProfilesApi(http) { cfg }
        return InboxRepository(
            ChatsApi(http, { "personal" }) { cfg }, hasInbox = { info.serverInfo().features.inbox }, profile = { "personal" }, others = { listOf("personal", "work") },
            answerApproval = { id, allow -> brain.answerApproval(id, allow) }, isGone = { (it as? BrainException)?.status == 404 },
            server = { cfg.address }, cache = null, frames = MutableSharedFlow<Frame>(), connected = MutableSharedFlow<Int>(), scope = scope, holdMs = holdMs, clock = { now },
        )
    }
    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }

    // ---- invented rows
    private val shed = chat("c1", "Shed plans", "personal", "needs_you", "approval", since = ago(3))
    private val drafts = "rm notes/draft-1.md notes/draft-2.md"
    private fun personal(): List<JsonObject> = listOf(
        approvalRow(shed, "a1", drafts, summary = "Delete 2 old drafts", created = ago(3)),
        row(chat("c2", "Seed order", "personal", "needs_you", "failed", since = ago(1))),
        row(chat("c3", "Bed layout", "personal", "working", since = ago(4)), project = "Garden"),
        row(chat("c4", "Fence quote", "personal", "unseen", since = ago(95), preview = "Two quotes are in. The cedar one is cheaper.")),
        row(chat("c5", "Morning weather", "personal", "unseen", since = ago(400), preview = "Dry until the evening.", kind = "auto")),
        row(chat("c6", "Tax folder", "personal", "snoozed", since = ago(900), snoozedUntil = ZonedDateTime.of(2026, 12, 24, 9, 0, 0, 0, zone).toInstant().toEpochMilli())),
    )
    private fun state(rows: List<JsonObject>, offline: Boolean = false, expired: Set<String> = emptySet()) =
        InboxState(available = true, profile = "personal", list = InboxParse.list(FakeInbox().also { it.items["personal"] = rows }.list("personal"), "personal"), offline = offline, asked = true, expired = expired)

    /** A chat of this phone with a message that did not go. */
    private val unsent = listOf(ChatSummary("s1", "Paint colors", profileId = "personal", lastAt = ago(30)))

    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var up = 0L
    /** When the finger came down, if the app only hears of it later. */
    private var landed: Long? = null
    private var height by mutableStateOf(800)
    private fun show(state: () -> InboxState, connected: Boolean = true, a: InboxActions = InboxActions(), snoozing: Boolean = false, notSent: List<ChatSummary> = emptyList(), covered: () -> Boolean = { false }) {
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background).testTag("shot")) {
                    InboxScreen(state(), connected, notSent, now, a, zone = zone, uptime = { up }, landed = { landed ?: up }, covered = covered())
                    if (snoozing) dev.dickey.hearth.feature.shell.OnSheet { sheet -> Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)).background(sheet).padding(top = 20.dp)) {
                        SnoozeChoices(InboxLogic.snoozeChoices(now, zone)) {}
                    } }
                }
            }
        }
        rule.waitForIdle()
        up = 10_000   // the first list has been on screen for a while
    }
    private fun shot(name: String) {
        rule.waitForIdle()
        rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/inbox/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/inbox/$name-light.png", RoborazziOptions())
        theme = ThemeChoice.Dark
        rule.waitForIdle()
    }
    private fun live(r: InboxRepository, onOpen: (String) -> Unit = {}) {
        runBlocking { r.refresh() }
        rule.setContent {
            val st by r.state.collectAsState()
            HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, 800.dp).background(Hearth.colors.background)) { InboxScreen(st, true, emptyList(), now, inboxActions(r, onOpen = { onOpen(it.chat.id) }), zone = zone, uptime = { up }, landed = { landed ?: up }) } }
        }
        rule.waitForIdle()
        up = 10_000
    }
    private fun settled() { rule.waitForIdle(); Thread.sleep(500); rule.waitForIdle() }

    // ---- what a tap and a swipe do

    @Test fun `the buttons end where the command does`() {
        fake.items["personal"] = personal(); live(repo())
        fun edge(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // The command stands 12 dp in from the box around it.
        val inset = 12 * rule.density.density
        assertEquals(edge("approval-text-a1").right + inset, edge("allow-a1").right, 1.5f); assertEquals(edge("approval-text-a1").left - inset, edge("deny-a1").left, 1.5f)
    }

    @Test fun `a full swipe either way on an approval row sends nothing`() {
        fake.items["personal"] = personal()
        val r = repo()
        val swiped = ArrayList<String>()
        live(r) { swiped += it }
        rule.onNodeWithTag("inbox-row-a1").performTouchInput { swipeRight() }
        settled()
        rule.onNodeWithTag("inbox-row-a1").performTouchInput { swipeLeft() }
        settled()
        // A swipe that starts on a button is not a tap on it.
        rule.onNodeWithTag("allow-a1").performTouchInput { swipeRight() }
        settled()
        rule.onNodeWithTag("deny-a1").performTouchInput { swipeLeft() }
        settled()
        assertEquals(emptyList<String>(), fake.changing())
        assertEquals("nor does a swipe open the chat", emptyList<String>(), swiped)
        assertNull(r.state.value.held)
        assertEquals("no snooze sheet either", 0, rule.onAllNodesWithText("Tomorrow").fetchSemanticsNodes().size)
        rule.onNodeWithTag("allow-a1").assertIsDisplayed().assertIsEnabled()
    }

    @Test fun `Allow sends one answer for its own row, however often it is tapped, and the other approval stays`() {
        fake.items["personal"] = listOf(approvalRow(shed, "a1", drafts, index = 1, count = 2), approvalRow(shed, "a2", "ls notes", index = 2, count = 2))
        val r = repo()
        live(r)
        rule.onNodeWithTag("allow-a1").performClick()
        runCatching { rule.onNodeWithTag("allow-a1").performClick() }
        rule.waitUntil(30_000) { r.state.value.items.map { it.id } == listOf("a2") }
        settled()
        assertEquals(listOf("POST /api/brain/approvals/a1?profile=personal {\"decision\":\"allow\"}"), fake.changing())
        rule.onNodeWithTag("allow-a2").assertIsDisplayed()
    }

    @Test fun `an approval that is gone shows Expired and is not sent again`() {
        fake.items["personal"] = listOf(approvalRow(shed, "a1", drafts)); fake.gone += "a1"
        val r = repo()
        live(r)
        rule.onNodeWithTag("deny-a1").performClick()
        rule.waitUntil(30_000) { "a1" in r.state.value.expired }
        rule.waitForIdle()
        rule.onNodeWithText("Expired").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("allow-a1").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("deny-a1").fetchSemanticsNodes().size)
        rule.onNodeWithText("Shed plans").assertIsDisplayed()
        settled()
        assertEquals(1, fake.changing().size)
    }

    @Test fun `a swipe settles, Undo takes it back and nothing is sent`() {
        fake.items["personal"] = personal()
        val r = repo(holdMs = 60_000)
        live(r)
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { swipeRight() }
        rule.waitUntil(30_000) { r.state.value.held != null }
        rule.waitForIdle()
        rule.onNodeWithText("Settled").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Fence quote").fetchSemanticsNodes().size)
        settled()
        assertEquals("nothing while the bar is up", emptyList<String>(), fake.changing())
        rule.onNodeWithText("Undo").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Fence quote").assertIsDisplayed()
        settled()
        assertEquals(emptyList<String>(), fake.changing())
    }

    @Test fun `a swipe without Undo sends one settle when the bar has gone`() {
        fake.items["personal"] = personal()
        val r = repo(holdMs = 300)
        live(r)
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { swipeRight() }
        rule.waitUntil(30_000) { fake.changing().isNotEmpty() && r.state.value.held == null }
        settled()
        assertEquals(listOf("POST /api/chats/c4/settle?profile=personal"), fake.changing())
        assertEquals(0, rule.onAllNodesWithText("Fence quote").fetchSemanticsNodes().size)
    }

    @Test fun `a swipe the other way asks until when, and sends that time`() {
        fake.items["personal"] = personal()
        val r = repo(holdMs = 300)
        live(r)
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals("nothing before a time is chosen", emptyList<String>(), fake.changing())
        rule.onNodeWithText("Tomorrow").performClick()
        rule.waitUntil(30_000) { fake.changing().isNotEmpty() }
        val nine = ZonedDateTime.of(2026, 12, 24, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(listOf("POST /api/chats/c4/snooze?profile=personal {\"until\":$nine}"), fake.changing())
    }

    @Test fun `a working row cannot be settled by a swipe`() {
        fake.items["personal"] = personal()
        val r = repo(holdMs = 100)
        live(r)
        rule.onNodeWithTag("inbox-row-c3").performTouchInput { swipeRight() }
        settled()
        assertNull(r.state.value.held)
        assertEquals(emptyList<String>(), fake.changing())
    }

    @Test fun `a tap on a row opens its chat`() {
        fake.items["personal"] = personal()
        val opened = ArrayList<String>()
        live(repo()) { opened += it }
        rule.onNodeWithText("Fence quote").performClick()
        rule.onNodeWithTag("inbox-row-a1").performClick()
        assertEquals(listOf("c4", "c1"), opened)
        assertEquals(emptyList<String>(), fake.changing())
    }

    // ---- what cannot be done

    @Test fun `offline with a kept list everything stays in place, greyed, and does nothing`() {
        var acted = 0
        val a = InboxActions(onAllow = { acted++ }, onDeny = { acted++ }, onSettle = { acted++ }, onSnooze = { _, _ -> acted++ }, onWake = { acted++ })
        show({ state(personal(), offline = true) }, a = a)
        rule.onNodeWithText("Offline").assertIsDisplayed()
        rule.onNodeWithTag("allow-a1").assertIsDisplayed().assertIsNotEnabled().performClick()
        rule.onNodeWithTag("deny-a1").assertIsDisplayed().assertIsNotEnabled().performClick()
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { swipeRight() }
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { swipeLeft() }
        rule.onNodeWithTag("inbox-row-c6").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(0, acted)
        assertEquals(0, rule.onAllNodesWithText("Tomorrow").fetchSemanticsNodes().size)
        rule.onNodeWithText("Fence quote").assertIsDisplayed()
    }

    @Test fun `the socket being down greys the buttons too`() {
        show({ state(personal()) }, connected = false)
        rule.onNodeWithText("Offline").assertIsDisplayed()
        rule.onNodeWithTag("allow-a1").assertIsNotEnabled()
    }

    @Test fun `a command of seven lines can be allowed, and the row says there is one more`() {
        val seven = (1..7).joinToString("\n") { "mv photos/roll-$it photos/sorted/" }; val did = ArrayList<String>()
        show({ state(listOf(approvalRow(shed, "a1", seven, summary = "Move 7 folders"))) }, a = InboxActions(onAllow = { did += it.approval!!.detail }))
        rule.onNodeWithText("1 more line").assertIsDisplayed()
        rule.onNodeWithTag("deny-a1").assertIsDisplayed().assertIsEnabled()
        rule.onNodeWithText(InboxLogic.PART_HINT).assertDoesNotExist()
        rule.onNodeWithTag("allow-a1").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(listOf(seven), did)
    }

    @Test fun `lines are counted as they wrap at this width`() {
        val long = "tar czf backup.tgz " + (1..40).joinToString(" ") { "notes/chapter-$it.md" }
        show({ state(listOf(approvalRow(shed, "a1", long, summary = "Pack 40 files"))) })
        rule.onNodeWithText("more lines", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("allow-a1").assertIsDisplayed().assertIsEnabled()
    }

    @Test fun `text the server cut offers no Allow, a whole short one does`() {
        show({ state(listOf(approvalRow(shed, "a1", "rm notes/old.txt", truncated = true), approvalRow(chat("c9", "Attic list", "personal", "needs_you", "approval"), "a9", "ls attic"))) })
        assertEquals(0, rule.onAllNodesWithTag("allow-a1").fetchSemanticsNodes().size)
        rule.onNodeWithTag("allow-a9").assertIsDisplayed().assertIsEnabled()
        rule.onNodeWithText("ls attic").assertIsDisplayed()
    }

    @Test fun `a reason this app does not know shows the title and Open, nothing else`() {
        var opened = 0
        show({ state(listOf(row(chat("c7", "Trip ideas", "personal", "needs_you", "question")))) }, a = InboxActions(onOpen = { opened++ }, onSettle = { opened += 100 }))
        rule.onNodeWithText("Trip ideas").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Allow").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Deny").fetchSemanticsNodes().size)
        rule.onNodeWithTag("inbox-row-c7").performTouchInput { swipeRight() }
        rule.waitForIdle()
        assertEquals("a swipe does nothing here", 0, opened)
        rule.onNodeWithTag("open-c7").performClick()
        assertEquals(1, opened)
    }

    @Test fun `rows stay where they are while a finger is down, and a row that moved ignores a tap at first`() {
        val two = listOf(approvalRow(shed, "a1", drafts), approvalRow(chat("c9", "Attic list", "personal", "needs_you", "approval"), "a9", "ls attic"))
        var st by mutableStateOf(state(two))
        val allowed = ArrayList<String>()
        show({ st }, a = InboxActions(onAllow = { allowed += it.id }))
        rule.onNodeWithTag("inbox").performTouchInput { down(Offset(centerX, height - 20f)) }
        // The first approval was answered elsewhere: the second would slide up into its place.
        st = state(two.drop(1))
        rule.waitForIdle()
        rule.onNodeWithTag("allow-a1").assertIsDisplayed()
        rule.onNodeWithTag("inbox").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag("allow-a1").fetchSemanticsNodes().size)
        // The row that slid up: a tap that was on its way to the old row does nothing.
        rule.onNodeWithTag("allow-a9").performClick()
        assertEquals(emptyList<String>(), allowed)
        up += 400
        rule.onNodeWithTag("allow-a9").performClick()
        assertEquals(listOf("a9"), allowed)
    }

    // ---- a tap only ever allows what was under the finger when it went down, and had been there for a moment

    private val asks = listOf("Shed", "Attic", "Fence", "Gutter", "Porch", "Cellar", "Garage", "Hedge")
    private fun asking() = asks.mapIndexed { i, n -> approvalRow(chat("q$i", "$n list", "personal", "needs_you", "approval", since = ago(20 - i)), "p$i", "ls ${n.lowercase()}", created = ago(20 - i)) }
    private fun middleOf(tag: String): Offset = rule.onNodeWithTag(tag).fetchSemanticsNode().let { n -> Offset(n.positionInRoot.x + n.size.width / 2f, n.positionInRoot.y + n.size.height / 2f) }
    private fun tapAt(p: Offset) { val top = rule.onNodeWithTag("shot").fetchSemanticsNode().positionInRoot; rule.onNodeWithTag("shot").performTouchInput { click(p - top) }; rule.waitForIdle() }
    private fun allows() = asks.indices.map { "allow-p$it" }.filter { rule.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `at the end of a long list a second tap in the same place allows nothing`() {
        var st by mutableStateOf(state(asking()))
        val allowed = ArrayList<String>()
        show({ st }, a = InboxActions(onAllow = { allowed += it.id }))
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(8)
        rule.waitForIdle()
        up += 1_000
        val finger = middleOf("allow-p7")
        tapAt(finger)
        assertEquals(listOf("p7"), allowed)
        // Its row leaves: the list is at its end, so the rows above slide down under the finger.
        st = state(asking().dropLast(1))
        rule.waitForIdle()
        val under = allows().any { val m = middleOf(it); kotlin.math.abs(m.y - finger.y) < 60f }
        assertTrue("another Allow is now under the finger", under)
        tapAt(finger)
        assertEquals("the second tap allowed something else", listOf("p7"), allowed)
        up += 400
        tapAt(finger)
        assertEquals("a moment later it is an ordinary button again", 2, allowed.size)
    }

    @Test fun `a button that was behind the bar at the bottom ignores the tap that was meant for the bar`() {
        val rows = state(asking())
        var st by mutableStateOf(rows.copy(note = "Couldn't settle that"))
        val allowed = ArrayList<String>()
        show({ st }, a = InboxActions(onAllow = { allowed += it.id }))
        val bar = rule.onNodeWithTag("inbox-bar").fetchSemanticsNode().boundsInRoot
        // Scroll until an Allow is laid out exactly behind the bar.
        var behind: Offset? = null
        for (i in 0 until 40) {
            behind = allows().map { middleOf(it) }.firstOrNull { it.y > bar.top + 10f && it.y < bar.bottom - 10f }
            if (behind != null) break
            rule.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 45f) }
            rule.waitForIdle()
        }
        up += 1_000
        st = rows
        rule.waitForIdle()
        tapAt(behind!!)
        assertEquals("it was not on screen when the tap was aimed", emptyList<String>(), allowed)
        up += 400
        tapAt(behind)
        assertEquals(1, allowed.size)
    }

    @Test fun `when the Offline line goes the rows that slid up ignore a tap at first`() {
        var st by mutableStateOf(state(asking(), offline = true))
        val allowed = ArrayList<String>()
        show({ st }, a = InboxActions(onAllow = { allowed += it.id }))
        st = state(asking())
        rule.waitForIdle()
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(emptyList<String>(), allowed)
        up += 400
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(listOf("p1"), allowed)
    }

    @Test fun `what comes out from under the drawer ignores a tap at first`() {
        var over by mutableStateOf(true)
        val allowed = ArrayList<String>()
        show({ state(asking()) }, a = InboxActions(onAllow = { allowed += it.id }), covered = { over })
        over = false
        rule.waitForIdle()
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals("the second tap of a double tap on the drawer", emptyList<String>(), allowed)
        up += 400
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(listOf("p1"), allowed)
    }

    @Test fun `when the finger came down counts, not when the app got to it`() {
        var over by mutableStateOf(true)
        val allowed = ArrayList<String>()
        show({ state(asking()) }, a = InboxActions(onAllow = { allowed += it.id }), covered = { over })
        over = false
        rule.waitForIdle()
        landed = up + 100; up += 900
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals("it came down 100 ms after the row was uncovered, on a busy phone", emptyList<String>(), allowed)
        landed = null
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(listOf("p1"), allowed)
    }

    @Test fun `a new preview or time under the finger does not stop the tap, another command does`() {
        fun asks(text: String, title: String, min: Int) = state(listOf(approvalRow(chat("c1", title, "personal", "needs_you", "approval", since = ago(min), preview = "Preview $min"), "a1", text, created = ago(min))))
        var st by mutableStateOf(asks("ls attic", "Attic list", 3))
        val did = ArrayList<String>()
        show({ st }, a = InboxActions(onAllow = { did += "allow " + it.approval?.detail }, onDeny = { did += "deny " + it.approval?.detail }, onOpen = { did += "open " + it.chat.title }))
        st = asks("ls attic", "Attic lists", 2)
        rule.waitForIdle()
        rule.onNodeWithTag("allow-a1").performClick(); rule.onNodeWithTag("deny-a1").performClick(); rule.onNodeWithText("Attic lists").performClick()
        assertEquals(listOf("allow ls attic", "deny ls attic", "open Attic lists"), did)
        did.clear()
        st = asks("rm attic", "Attic lists", 2)
        rule.waitForIdle()
        rule.onNodeWithTag("allow-a1").performClick(); rule.onNodeWithTag("deny-a1").performClick()
        assertEquals(emptyList<String>(), did)
        rule.onNodeWithText("Attic lists").performClick()
        assertEquals("the chat is the same one", listOf("open Attic lists"), did)
    }

    // ---- Allow with its command in view

    private val six = (1..6).joinToString("\n") { "mv roll-$it sorted/" }
    private fun sixes() = listOf("Shed", "Attic", "Fence", "Gutter", "Porch", "Cellar").mapIndexed { i, n -> approvalRow(chat("q$i", "$n list", "personal", "needs_you", "approval", since = ago(20 - i)), "p$i", six, created = ago(20 - i)) }
    private fun scroll(by: Float) { rule.onNode(hasScrollToIndexAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, by) }; rule.waitForIdle() }

    @Test fun `Allow works while part of its command is scrolled away, and not once all of it is`() {
        val did = ArrayList<String>()
        show({ state(sixes()) }, a = InboxActions(onAllow = { did += "allow " + it.id }, onDeny = { did += "deny " + it.id }))
        val list = rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val text = rule.onNodeWithTag("approval-text-p1", useUnmergedTree = true).fetchSemanticsNode()
        rule.onNodeWithTag("allow-p1").assertIsEnabled()
        // The first line is under the top bar: the rest is still there.
        val part = text.positionInRoot.y - list.top + 60f
        scroll(part)
        rule.onNodeWithTag("allow-p1").assertIsDisplayed().assertIsEnabled()
        scroll(-part)
        // The whole text is under the top bar, the buttons are not.
        val by = text.positionInRoot.y - list.top + text.size.height + 40f
        scroll(by)
        up += 1_000
        rule.onNodeWithTag("allow-p1").assertIsDisplayed().assertIsNotEnabled()
        tapAt(middleOf("allow-p1"))
        assertEquals(emptyList<String>(), did.filter { it.startsWith("allow") })
        tapAt(middleOf("deny-p1"))
        assertEquals(listOf("deny p1"), did.filter { !it.startsWith("open") })
        scroll(-by)
        rule.onNodeWithTag("allow-p1").assertIsEnabled()
        tapAt(middleOf("allow-p1"))
        assertEquals("it only just came into view", listOf("deny p1"), did)
        up += 400
        tapAt(middleOf("allow-p1"))
        assertEquals(listOf("deny p1", "allow p1"), did)
    }

    @Test fun `a command that cannot be on screen with its button can be allowed too`() {
        show({ state(sixes()) })
        rule.onNodeWithTag("allow-p0").assertIsDisplayed().assertIsEnabled()
        height = 200
        rule.waitForIdle()
        rule.onNodeWithTag("allow-p0").performScrollTo().assertIsDisplayed().assertIsEnabled()
        assertEquals(0, rule.onAllNodesWithText("Open").fetchSemanticsNodes().size)
        shot("approval-no-room")
        height = 800
        rule.waitForIdle()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        rule.waitForIdle()
        rule.onNodeWithTag("allow-p0").assertIsDisplayed().assertIsEnabled()
        assertEquals(0, rule.onAllNodesWithText("Open").fetchSemanticsNodes().size)
    }

    @Test fun `a larger font moves the rows, and they ignore a tap at first`() {
        var scale by mutableStateOf(1f)
        val allowed = ArrayList<String>()
        rule.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, scale)) {
                HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, 800.dp).background(Hearth.colors.background)) { InboxScreen(state(asking()), true, emptyList(), now, InboxActions(onAllow = { allowed += it.id }), zone = zone, uptime = { up }, landed = { landed ?: up }) } }
            }
        }
        rule.waitForIdle(); up = 10_000
        scale = 1.3f
        rule.waitForIdle()
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(emptyList<String>(), allowed)
        up += 400
        rule.onNodeWithTag("allow-p1").performClick()
        assertEquals(listOf("p1"), allowed)
    }

    @Test fun `a Not sent row opens its chat, without a connection too, and has no swipe`() {
        val opened = ArrayList<String>()
        val done = ArrayList<String>()
        show({ state(personal(), offline = true) }, notSent = unsent, a = InboxActions(onOpen = { opened += it.chat.id }, onSettle = { done += it.id }, onSnooze = { i, _ -> done += i.id }))
        rule.onNodeWithTag("inbox-row-not-sent:s1").performTouchInput { swipeRight() }
        settled()
        rule.onNodeWithTag("inbox-row-not-sent:s1").performClick()
        assertEquals(listOf("s1"), opened)
        assertEquals(emptyList<String>(), done)
    }

    @Test fun `with another profile on screen nothing of the last one is drawn, not even under a finger`() {
        var st by mutableStateOf(state(personal()))
        show({ st })
        rule.onNodeWithTag("inbox").performTouchInput { down(Offset(centerX, height - 20f)) }
        st = st.of("work")
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithText("Seed order").fetchSemanticsNodes().size)
        assertEquals("nor counted in the drawer", 0, drawerInbox(st, false) {}!!.needsYou)
        assertEquals("before the server says which profile is on, this phone's copy shows", 2, state(personal()).of(null).needsYou)
    }

    @Test fun `nothing waiting, not loading, and not reached`() {
        var st by mutableStateOf(InboxState(available = true, profile = "personal"))
        var retried = 0
        show({ st }, a = InboxActions(onRetry = { retried++ }))
        assertEquals("never a word while it loads", 0, rule.onAllNodesWithText("Loading", substring = true).fetchSemanticsNodes().size)
        st = state(emptyList())
        rule.onNodeWithText("Nothing waiting").assertIsDisplayed()
        st = InboxState(available = true, profile = "personal", offline = true, asked = true)
        rule.onNodeWithText("Couldn't reach the server").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test fun `the drawer has an Inbox row with the number, and none on an older server`() {
        val chats = listOf(ChatSummary("c1", "Shed plans", profileId = "personal", lastAt = ago(3)), ChatSummary("c4", "Fence quote", profileId = "personal", lastAt = ago(95)))
        var st by mutableStateOf(InboxState())
        var opened = 0
        rule.setContent {
            HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 520.dp).background(Hearth.colors.background)) { DrawerPanel(chats, "c1", 0, true, DrawerActions(), today = LocalDate.of(2026, 12, 23), inbox = drawerInbox(st, false) { opened++ }) }
            }
        }
        rule.waitForIdle()
        assertEquals("an older server: no Inbox row", 0, rule.onAllNodesWithText("Inbox").fetchSemanticsNodes().size)
        st = state(emptyList())
        rule.waitForIdle()
        rule.onNodeWithText("Inbox").assertIsDisplayed()
        assertEquals("no number at zero", 0, rule.onAllNodesWithTag("inbox-count", useUnmergedTree = true).fetchSemanticsNodes().size)
        st = state(personal())
        assertEquals("this phone's own rows are added", 3, drawerInbox(st, false, notSent = 1) {}!!.needsYou)
        rule.waitForIdle()
        rule.onNodeWithTag("inbox-count", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("2", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Inbox", useUnmergedTree = true).performClick()
        assertEquals(1, opened)
    }

    // ---- screenshots, dark and light

    @Test fun shotEmpty() { show({ state(emptyList()) }); rule.onNodeWithText("Nothing waiting").assertIsDisplayed(); shot("empty") }
    @Test fun shotOne() { show({ state(personal().take(1)) }); rule.onNodeWithTag("allow-a1").assertIsDisplayed(); shot("one") }
    @Test fun shotMany() { show({ state(personal()) }); shot("many") }
    @Test fun shotNotSent() { show({ state(personal()) }, notSent = unsent); rule.onNodeWithText("Not sent").assertIsDisplayed(); shot("not-sent") }
    @Test fun shotLongCommand() {
        val seven = (1..7).joinToString("\n") { "mv photos/roll-$it photos/sorted/" }
        show({ state(listOf(approvalRow(shed, "a1", seven, summary = "Move 7 folders", created = ago(3))) + personal().drop(1)) })
        rule.onNodeWithTag("allow-a1").assertIsDisplayed()
        shot("long-command")
    }
    @Test fun shotTwoApprovals() {
        show({ state(listOf(approvalRow(shed, "a1", drafts, summary = "Delete 2 old drafts", index = 1, count = 2, created = ago(3)), approvalRow(shed, "a2", "git push origin main", summary = "Push to the shared copy", index = 2, count = 2, created = ago(2))) + personal().drop(3)) })
        rule.onNodeWithTag("allow-a2").assertIsDisplayed()
        shot("two-approvals")
    }
    @Test fun shotOffline() { show({ state(personal(), offline = true) }); rule.onNodeWithText("Offline").assertIsDisplayed(); shot("offline") }
    @Test fun shotOfflineNothingKept() { show({ InboxState(available = true, profile = "personal", offline = true, asked = true) }); shot("offline-nothing-kept") }
    @Test fun shotExpired() { show({ state(personal(), expired = setOf("a1")) }); rule.onNodeWithText("Expired").assertIsDisplayed(); shot("expired") }
    @Test fun shotSnoozeSheet() { show({ state(personal()) }, snoozing = true); rule.onNodeWithText("Next week").assertIsDisplayed(); shot("snooze-sheet") }
    @Test fun shotUndoBar() {
        val s = state(personal())
        show({ s.copy(hidden = setOf("c4"), held = dev.dickey.hearth.data.InboxHeld("c4", "c4", "personal", null, "Settled")) })
        rule.onNodeWithText("Undo").assertIsDisplayed()
        shot("undo")
    }
    @Test fun shotSwipe() {
        show({ state(personal()) })
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { down(center); moveBy(Offset(60f, 0f)); moveBy(Offset(240f, 0f)) }
        rule.onNodeWithText("Settle").assertIsDisplayed()
        shot("swipe-settle")
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { cancel() }
    }
    @Test fun shotSwipeSnooze() {
        show({ state(personal()) })
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { down(center); moveBy(Offset(-60f, 0f)); moveBy(Offset(-240f, 0f)) }
        rule.onNodeWithText("Snooze").assertIsDisplayed()
        shot("swipe-snooze")
        rule.onNodeWithTag("inbox-row-c4").performTouchInput { cancel() }
    }
    @Test fun shotDrawer() {
        val chats = listOf(ChatSummary("c1", "Shed plans", profileId = "personal", lastAt = ago(3)), ChatSummary("c4", "Fence quote", profileId = "personal", lastAt = ago(95)), ChatSummary("c2", "Seed order", profileId = "personal", lastAt = ago(41)))
        val gold = Color(AccentChoice.Gold.value); val blue = Color(AccentChoice.Blue.value)
        val items = listOf(ProfileItem("personal", "Personal", gold, 3, "home"), ProfileItem("work", "Work", blue, 2, "briefcase"))
        val ui = ProfileUi(items[0], items, needs = setOf("work"))
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 520.dp).background(Hearth.colors.background).testTag("shot")) { DrawerPanel(chats, "c1", 0, true, DrawerActions(), today = LocalDate.of(2026, 12, 23), profile = ui, inbox = DrawerInbox(2)) }
            }
        }
        rule.onNodeWithTag("profile-needs", useUnmergedTree = true).assertIsDisplayed()
        shot("drawer")
    }
    @Test fun shotProfileSheet() {
        val gold = Color(AccentChoice.Gold.value); val blue = Color(AccentChoice.Blue.value)
        val items = listOf(ProfileItem("personal", "Personal", gold, 3, "home"), ProfileItem("work", "Work", blue, 2, "briefcase"))
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, 220.dp).background(Hearth.colors.background).padding(top = 16.dp).testTag("shot")) { ProfileSheetContent(ProfileUi(items[0], items, needs = setOf("work"))) {} }
            }
        }
        rule.onNodeWithTag("needs-work", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("only a dot: no number of Work's", 0, rule.onAllNodesWithText("1", useUnmergedTree = true).fetchSemanticsNodes().size)
        shot("profile-sheet")
    }
}

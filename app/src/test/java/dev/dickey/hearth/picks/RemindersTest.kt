package dev.dickey.hearth.picks

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.data.BrainCodecs
import dev.dickey.hearth.data.Reminder
import dev.dickey.hearth.data.RemindersRepository
import dev.dickey.hearth.data.WaitingReminder
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.RowKind
import dev.dickey.hearth.feature.inbox.Swipe
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.T0
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.notify.Alerts
import dev.dickey.hearth.notify.NotedQuestions
import dev.dickey.hearth.notify.Notifier
import dev.dickey.hearth.notify.ReminderWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** One-time reminders: they arrive as an event or after a reconnection, are said once each, and again when a snooze ends. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemindersTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeInbox()
    private val server = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (fake.owns(request)) fake.handle(request) else MockResponse.Builder().code(404).build() }
        s.start()
    }
    private val cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val connected = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    @Volatile private var has = true
    @Volatile private var wanted = true
    @Volatile private var screen: String? = null
    private val said = CopyOnWriteArrayList<String>()
    private val alerts = object : Alerts {
        override fun done(sessionId: String, title: String, text: String) { said += "done" }
        override fun automation(sessionId: String, name: String, text: String) {}
        override fun approval(sessionId: String, approvalId: String, summary: String) {}
        override fun clearApproval(approvalId: String) {}
        override fun reminder(w: WaitingReminder, silent: Boolean) { said += "say ${w.chat.id} ${w.reminder.text}" + if (silent) " silent" else "" }
        override fun clearReminder(chat: String) { said += "clear $chat" }
    }
    private val repo = RemindersRepository(ChatsApi(OkHttpClient()) { cfg }, { has }, { listOf("personal", "work") }, frames, connected, scope)
        .also { until("listening") { frames.subscriptionCount.value > 0 && connected.subscriptionCount.value > 0 } }
    private fun watch() = ReminderWatcher(repo.state, alerts, NotedQuestions(File(tmp.root, "noted")), { wanted }, { it == screen }, { it == "work" }, scope).start()

    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }
    private fun until(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 20_000; while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; said $said"); Thread.sleep(10) } }

    private fun reminding(id: String, text: String?, at: Long = T0, profile: String = "personal", state: String? = "needs_you", late: Boolean = false, due: Long = at) =
        JsonObject(chat(id, "Reminders", profile, state, "reminder".takeIf { state == "needs_you" }, since = at) + ("reminder" to (text?.let { buildJsonObject { put("text", it); put("at", at); put("due", due); put("late", late) } } ?: kotlinx.serialization.json.JsonNull)))
    private fun hear(c: JsonObject) { frames.tryEmit(Frame("chats.changed", null, null, buildJsonObject { put("type", "chats.changed"); put("chatId", c["id"]!!); put("chat", c) })) }

    @Test fun `one that comes is said once, and taken back when the chat was read`() {
        watch(); connected.tryEmit(1); until("the first look") { repo.state.value.loaded }
        hear(reminding("r1", "Call the bank")); until("it is said") { said.toList() == listOf("say r1 Call the bank") }
        hear(reminding("r1", "Call the bank")); Thread.sleep(100); connected.tryEmit(2)
        fake.items["personal"] = listOf(row(reminding("r1", "Call the bank"))); connected.tryEmit(3); until("another look") { fake.calls.count { "/api/inbox" in it } >= 4 }; Thread.sleep(100)
        assertEquals(1, said.count { it.startsWith("say") })
        said.clear(); hear(reminding("r1", "Water the plants", T0 + 5)); until("the next one") { said.toList() == listOf("say r1 Water the plants") }
        hear(reminding("r1", null, state = null)); until("it was read") { said.last() == "clear r1" }
    }

    @Test fun `one that came while nobody listened is found after the connection, in every profile`() {
        fake.items["personal"] = listOf(row(chat("c1", "Shed", "personal", "unseen"))); fake.items["work"] = listOf(row(reminding("w1", "Send the invoice", profile = "work")))
        watch(); connected.tryEmit(1); until("it is said, without a sound in a profile that wants none") { said.toList() == listOf("say w1 Send the invoice silent") }
    }

    @Test fun `after a restart the same one is not said again, and one that was seen meanwhile is taken back`() {
        File(tmp.root, "noted").writeText("r1@$T0\nr2@$T0"); fake.items["personal"] = listOf(row(reminding("r1", "Call the bank")))
        watch(); Thread.sleep(100); assertTrue("nothing is known before the server was asked", said.isEmpty())
        connected.tryEmit(1); until("the look") { said.isNotEmpty() }; Thread.sleep(100); assertEquals(listOf("clear r2"), said.toList())
    }

    @Test fun `a snoozed one is said again, once, when it comes back`() {
        watch(); connected.tryEmit(1); until("the first look") { repo.state.value.loaded }
        hear(reminding("r1", "Call the bank")); until("said") { said.size == 1 }
        hear(reminding("r1", "Call the bank", state = "snoozed")); until("put off") { said.last() == "clear r1" }
        hear(reminding("r1", "Call the bank")); until("said again") { said.size == 3 }; hear(reminding("r1", "Call the bank")); Thread.sleep(100)
        assertEquals(listOf("say r1 Call the bank", "clear r1", "say r1 Call the bank"), said.toList())
    }

    @Test fun `news that comes while the lists are read is newer than they are`() {
        val hold = CountDownLatch(1); fake.items["personal"] = listOf(row(reminding("r1", "Call the bank"))); fake.slow["/api/inbox"] = hold
        connected.tryEmit(1); until("asked") { fake.calls.any { "/api/inbox" in it } }
        hear(reminding("r1", null, state = null)); hear(reminding("r2", "Buy oat milk")); until("heard") { "r2" in repo.state.value.waiting }
        hold.countDown(); until("read") { repo.state.value.loaded }
        assertEquals(setOf("r2"), repo.state.value.waiting.keys)
    }

    @Test fun `not on the screen, not when switched off, not asked of a server without them`() {
        screen = "r1"; watch(); has = false; fake.items["personal"] = listOf(row(reminding("r9", "Nothing"))); connected.tryEmit(1); until("the look") { repo.state.value.loaded }
        assertTrue(fake.calls.none { "/api/inbox" in it })
        hear(reminding("r1", "Call the bank")); wanted = true; Thread.sleep(150); assertTrue("$said", said.isEmpty())
        wanted = false; hear(reminding("r2", "Buy oat milk")); Thread.sleep(150); assertTrue("$said", said.isEmpty())
    }

    @Test fun `quiet hours do not take its sound, notifications that are off do`() {
        val body = """{"profiles":[{"id":"night","name":"Night","notifications":{"enabled":true,"quietHours":{"from":"00:00","to":"23:59"}}},{"id":"off","name":"Off","notifications":{"enabled":false}}],"active":"night"}"""
        val s = MockWebServer(); s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath == "/api/profiles") MockResponse.Builder().body(body).build() else MockResponse.Builder().code(404).build() }; s.start()
        val c = dev.dickey.hearth.AppContainer(ApplicationProvider.getApplicationContext(), dev.dickey.hearth.data.PlainSecretBox())
        try {
            kotlinx.coroutines.runBlocking { c.settings.saveServer(ServerConfig(s.url("/").toString().trimEnd('/'), "test-token")); c.profiles.refresh() }
            assertTrue("quiet all day", c.profiles.state.value.profiles.first { it.id == "night" }.notifications.silentAt(java.time.LocalTime.NOON))
            assertTrue(!c.remindsSilently("night")); assertTrue(c.remindsSilently("off"))
        } finally { c.scope.cancel(); s.close() }
    }

    @Test fun `the notification says the reminder, whole, and can be answered`() {
        val app: Application = ApplicationProvider.getApplicationContext(); shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val n = Notifier(app).also { it.replyIn = { id -> id to "personal" } }; val nm = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        val w = WaitingReminder(ChatParse.chat(reminding("r1", "Call the bank\nand ask for Ann"))!!, Reminder("Call the bank\nand ask for Ann", T0), false)
        val one = n.reminderNotification(w)
        assertEquals("Reminder", one.extras.getString(Notification.EXTRA_TITLE)); assertEquals("Call the bank\nand ask for Ann", one.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()); assertEquals(listOf("Reply"), one.actions.map { it.title.toString() })
        n.reminder(w); n.reminder(w.copy(reminder = Reminder("Another", T0 + 1))); assertEquals(1, nm.size()); n.clearReminder("r1"); assertEquals(0, nm.size())
    }

    @Test fun `in the Inbox it has its words, and can be settled and put off`() {
        val zone = ZoneId.of("America/Chicago")
        fun line(c: JsonObject, now: Long = T0) = InboxLogic.rows(InboxParse.list(fake.also { it.items["personal"] = listOf(row(c)) }.list("personal"), "personal").items, "personal", emptySet(), emptyList(), now, zone).single()
        val r = line(reminding("r1", "Call the bank"))
        assertEquals(RowKind.Reminder, r.kind); assertEquals("Call the bank", r.second); assertEquals(Swipe.Settle, r.swipeRight); assertEquals(Swipe.Snooze, r.swipeLeft)
        assertEquals("Was due 12 PM\nCall the bank", line(reminding("r1", "Call the bank", late = true, due = T0 - 2 * 3_600_000)).second)
        assertEquals("Was due yesterday, 2 PM\nCall the bank", line(reminding("r1", "Call the bank", late = true, due = T0 - 86_400_000)).second)
        assertEquals("a reason without its words", RowKind.Unknown, line(reminding("r1", null)).kind)
    }

    @Test fun `an automation that happens once is read as one, and its time is not sent back`() {
        val a = BrainCodecs.automations.decode(parseObject("""{"id":"a1","name":"Bank","once":"2026-03-06T09:00","action":"remind","done":null,"schedule":"","whenText":"Friday, March 6 at 9:00 AM","prompt":"Call the bank","enabled":true}""")!!)!!
        assertTrue(a.once && a.remind && !a.done); assertNull(BrainCodecs.automations.encode(a)["schedule"]); assertNull(BrainCodecs.automations.encode(a)["once"])
        assertTrue(BrainCodecs.automations.decode(parseObject("""{"id":"a1","once":"2026-03-06T09:00","done":1772805600123}""")!!)!!.done)
        val old = BrainCodecs.automations.decode(parseObject("""{"id":"a2","name":"News","schedule":"0 8 * * *"}""")!!)!!; assertTrue(!old.once && !old.done && !old.remind)
    }
}

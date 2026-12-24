package dev.dickey.hearth.picks

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ReplyResult
import dev.dickey.hearth.data.ReplySender
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatSends
import dev.dickey.hearth.feature.chat.KeptCodec
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.chat.SendLedger
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.notify.Alerts
import dev.dickey.hearth.notify.ApprovalNote
import dev.dickey.hearth.notify.Notifier
import dev.dickey.hearth.notify.ReplyReceiver
import dev.dickey.hearth.notify.ReplyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** A reply typed in a notification: one message whatever happens on the way, and never lost. Real REST client and ledger, in-memory server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val fake = FakePicks()
    private val server = fake.server()
    private val address = server.url("/").toString().trimEnd('/')
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    private val dir by lazy { File(tmp.root, "outbox") }
    private val ledger by lazy { SendLedger(dir) }
    private fun sender(l: SendLedger = ledger) = ReplySender(ChatsApi(http) { ServerConfig(address, "test-token") }, l, { address }, { it }, listOf(10, 10))
    private val id = ReplySender.requestId("notice-1", "Go on")

    @Before fun allow() { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) }
    @After fun tearDown() { runCatching { server.close() } }

    @Test fun `it goes once, with its profile, and nothing is kept after that`() = runBlocking {
        assertEquals(ReplyResult.Sent, sender().send("c1", "work", "Go on", id))
        assertEquals(listOf("work c1 Go on"), fake.sent.toList()); assertTrue(fake.posts().single().startsWith("POST /api/chats/c1/messages?profile=work "))
        assertTrue(ledger.all().isEmpty())
        // The receiver runs a second time, in this app or in a new one.
        assertEquals(ReplyResult.Sent, sender().send("c1", "work", "Go on", id))
        assertEquals(ReplyResult.Sent, sender(SendLedger(dir)).send("c1", "work", "Go on", id))
        assertEquals(1, fake.sent.size)
    }

    @Test fun `it is on disk before the first try`() = runBlocking {
        var seen: List<KeptSend>? = null
        fake.onMessage = { seen = SendLedger(dir, tidy = false).all() }
        sender().send("c1", "work", "Go on", id)
        val e = seen!!.single()
        assertEquals(listOf(id, "c1", "work", "Go on", KeptSend.UNSENT), listOf(e.id, e.chat, e.profile, e.text, e.state)); assertTrue(e.rest && e.tried)
    }

    @Test fun `a lost reply is asked again with the same id`() = runBlocking {
        fake.loseReplies = 2
        assertEquals(ReplyResult.Sent, sender().send("c1", "work", "Go on", id))
        assertEquals(3, fake.posts().size); assertEquals(1, fake.sent.size)
    }

    @Test fun `two runs at once are one message`() = runBlocking {
        fake.loseReplies = 1; val s = sender()
        val all = List(4) { async(Dispatchers.Default) { s.send("c1", "work", "Go on", id) } }.map { it.await() }
        assertTrue("$all", all.all { it == ReplyResult.Sent || it == ReplyResult.Busy }); assertEquals(1, fake.sent.size)
    }

    @Test fun `no connection - it is kept as not sent, also for the next start, and Retry cannot double it`() = runBlocking {
        fake.loseReplies = 3
        assertEquals(ReplyResult.NotSent(ReplySender.OFFLINE), sender().send("c1", "work", "Go on", id))
        assertEquals(setOf("c1"), ledger.notSentChats(address)); assertTrue("nothing sends it by itself", ledger.chats(address).isEmpty())
        val next = SendLedger(dir); assertEquals("Go on", next.all().single().text)
        // The server had taken it: Retry finds that out instead of sending a second one.
        assertEquals(ReplyResult.Sent, sender(next).again(id)); assertEquals(1, fake.sent.size); assertTrue(next.all().isEmpty())
    }

    @Test fun `refused - the server's words, and the text is kept`() = runBlocking {
        fake.refuse = "signed_out" to "Claude is signed out."
        assertEquals(ReplyResult.NotSent("Claude is signed out."), sender().send("c1", "work", "Go on", id))
        assertEquals(false, ledger.get(id)!!.tried); assertTrue(fake.sent.isEmpty())
        fake.refuse = null
        assertEquals(ReplyResult.Sent, sender().again(id)); assertEquals(1, fake.sent.size)
    }

    @Test fun `what cannot be written down is not tried`() = runBlocking {
        val blocked = File(tmp.root, "file").also { it.writeText("x") }
        assertEquals(ReplyResult.NotSent(ReplySender.NOT_KEPT, kept = false), sender(SendLedger(File(blocked, "outbox"))).send("c1", "work", "Go on", id))
        assertTrue(fake.posts().isEmpty())
    }

    @Test fun `Retry in the chat goes the way it came`() = runBlocking {
        fake.refuse = "signed_out" to "Claude is signed out."; sender().send("c1", "work", "Go on", id)
        val c = AppContainer(app, PlainSecretBox())
        try {
            val chat = ChatController("c1", c.client, c.sessions, c.transcripts, c.scope, sends = ChatSends(ledger, "c1", "c1", { address }), restAgain = { sender().again(it) })
            chat.prime()
            val row = chat.state.value.transcript.unsent.single(); assertEquals("Go on", row.text)
            assertEquals(false, chat.resendUnsent(row.n)); assertEquals("Claude is signed out.", chat.state.value.error); assertEquals(1, ledger.all().size)
            fake.refuse = null
            assertTrue(chat.resendUnsent(row.n)); assertTrue(chat.state.value.transcript.unsent.isEmpty()); assertEquals(listOf("work c1 Go on"), fake.sent.toList())
            assertEquals("one id for every try", 1, fake.posts().toSet().size)
        } finally { c.scope.cancel() }
    }

    @Test fun `the ids - one per notification and text`() {
        assertEquals(id, ReplySender.requestId("notice-1", "Go on"))
        assertNotEquals(id, ReplySender.requestId("notice-2", "Go on")); assertNotEquals(id, ReplySender.requestId("notice-1", "Stop"))
        assertTrue(id.matches(Regex("[A-Za-z0-9_.:-]{8,100}")))
        val e = KeptSend("i", "c", "c", "s", text = "t", rest = true); assertTrue(KeptCodec.unpack(KeptCodec.pack(e))!!.rest)
    }

    // ---- the notification
    private val nm get() = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
    private fun notifier() = Notifier(app).also { n -> n.replyIn = { if (it == "s1") "c1" to "work" else null } }
    private fun labels(n: Notification) = n.actions.orEmpty().map { it.title.toString() }
    private fun ask(vararg answers: String) = Asked("work", Question("q1", "s1", "Which color?", answers.toList()))

    @Test fun `Reply is on done and on questions with room for it, never on an approval, and only where it can be sent`() {
        val n = notifier()
        n.done("s1", "Hearth", "Finished the list"); val done = nm.allNotifications.single()
        assertEquals(listOf("Reply"), labels(done)); val a = done.actions.single()
        assertTrue("behind the lock screen", a.isAuthenticationRequired); assertEquals(ReplyReceiver.KEY_TEXT, a.remoteInputs.single().resultKey)
        assertEquals("Android has to be able to add the text", 0, shadowOf(a.actionIntent).flags and PendingIntent.FLAG_IMMUTABLE)
        assertEquals(ReplyReceiver::class.java.name, shadowOf(a.actionIntent).savedIntent.component!!.className)
        n.done("s2", "Hearth", "Other"); assertTrue(nm.allNotifications.any { labels(it).isEmpty() })
        assertEquals(listOf("Red", "Blue", "Reply"), labels(n.questionNotification("", ask("Red", "Blue"))))
        assertEquals(listOf("A", "B", "C"), labels(n.questionNotification("", ask("A", "B", "C"))))
        assertEquals(listOf("A", "B", "Open"), labels(n.questionNotification("", ask("A", "B", "C", "D"))))
        assertEquals(listOf("Allow", "Deny"), labels(n.approvalNotification("", "s1", "a1", ApprovalNote("Run ls", "ls", true))))
    }

    @Test fun `every notification has its own notice, so the same words can be said again later`() {
        val n = notifier()
        fun notice(): ReplyTo { n.done("s1", "Hearth", "x"); return ReplyReceiver.read(shadowOf(nm.allNotifications.single().actions.single().actionIntent).savedIntent)!! }
        val one = notice(); val two = notice()
        assertEquals("c1" to "work", one.chat to one.profile); assertNotEquals(one.notice, two.notice); assertEquals(one.noteId, two.noteId)
    }

    @Test fun `what becomes of it takes the notification's place`() {
        val n = notifier(); n.done("s1", "Hearth", "Finished the list")
        val to = ReplyReceiver.read(shadowOf(nm.allNotifications.single().actions.single().actionIntent).savedIntent)!!
        n.replyState(to, "Sent: Go on", true)
        nm.allNotifications.single().let { assertEquals("Sent: Go on", it.extras.getString(Notification.EXTRA_TEXT)); assertTrue(it.timeoutAfter > 0); assertTrue(labels(it).isEmpty()) }
        n.replyState(to, "Not sent. Go on", false)
        nm.allNotifications.single().let { assertEquals("Not sent. Go on", it.extras.getString(Notification.EXTRA_TEXT)); assertEquals(0L, it.timeoutAfter); assertTrue(labels(it).isEmpty()) }
        // A question still waits: its answers stay, without a second place to type the same thing.
        n.question("", ask("Red", "Blue")); val q = nm.allNotifications.first { "Red" in labels(it) }
        n.replyState(ReplyReceiver.read(shadowOf(q.actions.last().actionIntent).savedIntent)!!, "Not sent. Green", false)
        val after = nm.allNotifications.single { "Red" in labels(it) }
        assertEquals(listOf("Red", "Blue"), labels(after)); assertEquals("Hearth has a question", after.extras.getString(Notification.EXTRA_TITLE)); assertEquals("Not sent. Green", after.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test fun `from the typed text to the server, and what is said`() {
        val c = AppContainer(app, PlainSecretBox()); val said = CopyOnWriteArrayList<String>()
        val alerts = object : Alerts {
            override fun done(sessionId: String, title: String, text: String) {}
            override fun automation(sessionId: String, name: String, text: String) {}
            override fun approval(sessionId: String, approvalId: String, summary: String) {}
            override fun clearApproval(approvalId: String) {}
            override fun replyState(to: ReplyTo, line: String, sent: Boolean) { said += "$sent $line" }
        }
        try {
            runBlocking {
                c.settings.saveServer(ServerConfig(address, "test-token"))
                val to = ReplyTo("c1", "work", "Hearth", "n1", 7)
                ReplyReceiver.reply(c, to, "Go on", alerts); ReplyReceiver.reply(c, to, "Go on", alerts)
                assertEquals(1, fake.sent.size); assertEquals("true Sent: Go on", said[0])
                ReplyReceiver.reply(c, to, " ", alerts); assertEquals("false Nothing was typed.", said.last())
                fake.refuse = "signed_out" to "Claude is signed out."
                ReplyReceiver.reply(c, to, "Then stop", alerts); assertEquals("false Not sent. Claude is signed out. Try again in the chat.\nThen stop", said.last())
                assertEquals(setOf("c1"), c.sendLedger.notSentChats(address))
            }
        } finally { c.scope.cancel() }
    }

    @Test fun `Android's own way of handing over the text`() {
        val i = Intent(app, ReplyReceiver::class.java)
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(ReplyReceiver.KEY_TEXT).build()), i, Bundle().also { it.putCharSequence(ReplyReceiver.KEY_TEXT, "Go on") })
        assertEquals("Go on", RemoteInput.getResultsFromIntent(i)!!.getCharSequence(ReplyReceiver.KEY_TEXT).toString()); assertNull(ReplyReceiver.read(i))
    }
}

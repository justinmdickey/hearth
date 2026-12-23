package dev.dickey.hearth.picks

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.QuestionsState
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.notify.Alerts
import dev.dickey.hearth.notify.NotedQuestions
import dev.dickey.hearth.notify.Notifier
import dev.dickey.hearth.notify.QuestionReceiver
import dev.dickey.hearth.notify.QuestionWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** The notification of a question: said once, taken back when it is settled anywhere, and its buttons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QuestionNotifyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val state = MutableStateFlow(QuestionsState())
    private val said = CopyOnWriteArrayList<String>()
    private val alerts = object : Alerts {
        override fun done(sessionId: String, title: String, text: String) { said += "done" }
        override fun automation(sessionId: String, name: String, text: String) {}
        override fun approval(sessionId: String, approvalId: String, summary: String) {}
        override fun clearApproval(approvalId: String) {}
        override fun question(project: String, a: Asked, note: String?, silent: Boolean) { said += "ask ${a.q.id}" + (if (silent) " silent" else "") + (note?.let { " $it" } ?: "") }
        override fun clearQuestion(questionId: String) { said += "clear $questionId" }
        override fun questionSettled(project: String, a: Asked, line: String) { said += "settled ${a.q.id} $line" }
    }
    @Volatile private var screen: String? = null
    @Volatile private var wanted = true
    @Volatile private var quiet = false
    private fun ask(id: String = "q1", chat: String = "c1", answers: List<String> = listOf("Gravel", "Wood chips")) = Asked("personal", Question(id, chat, "What should the path be made of?", answers))
    private fun watch(file: File) = QuestionWatcher(state, alerts, NotedQuestions(file), { wanted }, { it == screen }, { null }, { if (it == "t1") "test-garden" else "Garden" }, { quiet }, scope).start()
    private fun waiting(vararg a: Asked) = a.associateBy { it.q.id }

    @After fun tearDown() { scope.cancel() }

    @Test fun `said once, and taken back when it is settled`() = runBlocking {
        val file = File(tmp.root, "noted"); watch(file)
        state.value = QuestionsState(waiting(ask()), loaded = true); eventually { said.toList() == listOf("ask q1") }
        state.value = QuestionsState(waiting(ask(), ask("q2", "c2")), loaded = true); eventually { said.size == 2 }
        state.value = QuestionsState(waiting(ask("q2", "c2")), settled = setOf("q1"), loaded = true); eventually { said.size == 3 }
        assertEquals(listOf("ask q1", "ask q2", "clear q1"), said.toList())
    }

    @Test fun `after the app was closed - not said again, and one settled meanwhile goes`() = runBlocking {
        val file = File(tmp.root, "noted").also { it.writeText("q1\nq9") }; watch(file)
        delay(150); assertTrue("nothing is known before the server was asked", said.isEmpty())
        state.value = QuestionsState(waiting(ask()), loaded = true); eventually { said.isNotEmpty() }; delay(100)
        assertEquals(listOf("clear q9"), said.toList())
        assertEquals(setOf("q1"), NotedQuestions(file).all())
    }

    @Test fun `not while it is on the screen, not when switched off, not for a test chat, and silent in quiet hours`() = runBlocking {
        watch(File(tmp.root, "noted")); screen = "c1"
        state.value = QuestionsState(waiting(ask()), loaded = true); delay(150); assertTrue(said.isEmpty())
        screen = null; state.value = QuestionsState(waiting(ask()), snoozed = setOf("x"), loaded = true); delay(150); assertTrue("seen is seen", said.isEmpty())
        wanted = false; state.value = QuestionsState(waiting(ask("q2", "c2")), loaded = true); delay(150)
        wanted = true; state.value = QuestionsState(waiting(ask("q3", "t1")), loaded = true); delay(150)
        assertTrue("$said", said.none { it.startsWith("ask") })
        quiet = true; state.value = QuestionsState(waiting(ask("q4", "c4")), loaded = true); eventually { "ask q4 silent" in said }
    }

    @Test fun `a chat that is put off loses its notification`() = runBlocking {
        watch(File(tmp.root, "noted"))
        state.value = QuestionsState(waiting(ask()), loaded = true); eventually { said.size == 1 }
        state.value = QuestionsState(waiting(ask()), snoozed = setOf("c1"), loaded = true); eventually { "clear q1" in said }
        // The snooze is over: said again, once.
        state.value = QuestionsState(waiting(ask()), loaded = true); eventually { said.size == 3 }
        state.value = QuestionsState(waiting(ask(), ask("q2", "c2")), snoozed = setOf("c2"), loaded = true); delay(100)
        assertEquals(listOf("ask q1", "clear q1", "ask q1"), said.toList())
        // One that was put off before this phone heard of it is said when the snooze ends.
        state.value = QuestionsState(waiting(ask(), ask("q2", "c2")), loaded = true); eventually { said.size == 4 }
        assertEquals("ask q2", said.last())
    }

    private fun labels(n: Notification) = n.actions.orEmpty().map { it.title.toString() }

    @Test fun `up to three answers are buttons, with four the first two and Open`() {
        val n = Notifier(app)
        assertEquals(listOf("Gravel", "Wood chips"), labels(n.questionNotification("", ask())))
        assertEquals(listOf("A", "B", "C"), labels(n.questionNotification("", ask(answers = listOf("A", "B", "C")))))
        val four = n.questionNotification("Soda tracker", ask(answers = listOf("A", "B", "C", "D")))
        assertEquals(listOf("A", "B", "Open"), labels(four))
        assertEquals("Soda tracker has a question", four.extras.getString(Notification.EXTRA_TITLE))
        assertTrue("all four can be read", four.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().endsWith("\u2022 A\n\u2022 B\n\u2022 C\n\u2022 D"))
        assertTrue("behind the lock screen", n.questionNotification("", ask()).actions.all { it.isAuthenticationRequired })
    }

    @Test fun `each button carries its own answer, exactly`() {
        val n = Notifier(app).questionNotification("", ask(answers = listOf("Gravel", "Wood  chips")))
        val sent = n.actions.map { shadowOf(it.actionIntent).savedIntent }
        assertEquals(listOf("Gravel", "Wood  chips"), sent.map { it.getStringExtra("label") })
        assertEquals(ask(answers = listOf("Gravel", "Wood  chips")), QuestionReceiver.read(sent[1]))
        assertEquals(QuestionReceiver::class.java.name, sent[0].component!!.className)
    }

    @Test fun `a tap on a button answers over REST - taken, too late, and no connection`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val fake = FakePicks(); val server = fake.server()
        val c = AppContainer(app, PlainSecretBox())
        try {
            runBlocking {
                c.settings.saveServer(ServerConfig(server.url("/").toString().trimEnd('/'), "test-token"))
                fake.ask("q1"); QuestionReceiver.answer(c, ask(), "Gravel", alerts)
                assertEquals("Gravel", fake.questions[0].answer); assertEquals(listOf("clear q1"), said.toList()); said.clear()
                fake.ask("q2").let { it.status = "answered"; it.answer = "Wood chips" }; QuestionReceiver.answer(c, ask("q2"), "Gravel", alerts)
                assertEquals(listOf("clear q2", "settled q2 This question was already answered. Answer: Wood chips"), said.toList()); said.clear()
                fake.ask("q3"); fake.refuse = "signed_out" to "Claude is signed out."; QuestionReceiver.answer(c, ask("q3"), "Gravel", alerts)
                assertEquals(listOf("ask q3 silent Claude is signed out."), said.toList())
            }
        } finally { c.scope.cancel(); server.close() }
    }

    @Test fun `posting and clearing use the same notification`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val n = Notifier(app); val nm = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        n.question("", ask()); assertEquals(1, nm.size())
        n.question("", ask(), note = "Claude is signed out.", silent = true); assertEquals(1, nm.size())
        n.clearQuestion("q1"); assertEquals(0, nm.size())
        assertNotNull(Intent(app, QuestionReceiver::class.java).let { app.packageManager.queryBroadcastReceivers(it, 0) }.firstOrNull())
    }
}

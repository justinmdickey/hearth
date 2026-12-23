package dev.dickey.hearth.picks

import dev.dickey.hearth.data.AnswerResult
import dev.dickey.hearth.data.QuestionsRepository
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.QuestionParse
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProfilesApi
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.picks.FakePicks.Companion.changed
import dev.dickey.hearth.picks.FakePicks.Companion.frame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

/** Questions between the server and the phone: how they arrive without a push, and that exactly one answer goes. Real REST client, in-memory server. */
class QuestionsRepositoryTest {
    private val fake = FakePicks()
    private val server = fake.server()
    @Volatile private var cfg = ServerConfig(server.url("/").toString().trimEnd('/'), "test-token")
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val connected = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    private val repo = QuestionsRepository(ChatsApi(http) { cfg }, { ProfilesApi(http) { cfg }.serverInfo().features.questions }, { listOf("personal", "work") }, frames, connected, scope, listOf(10, 10))
        .also { until("listening") { frames.subscriptionCount.value > 0 && connected.subscriptionCount.value > 0 } }

    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }
    private fun until(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 30_000; while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(10) } }
    private fun waiting() = repo.state.value.waiting.keys

    @Test fun `every connection asks every profile`() {
        fake.ask("q1"); fake.ask("q2", profile = "work", chat = "w1")
        connected.tryEmit(1)
        until("both") { waiting() == setOf("q1", "q2") && repo.state.value.loaded }
        assertEquals("work", repo.state.value.waiting.getValue("q2").profile)
        // Answered on another device while this phone was away.
        fake.questions[0].status = "answered"
        connected.tryEmit(2)
        until("one left") { waiting() == setOf("q2") }
        assertTrue("q1" in repo.state.value.settled)
    }

    @Test fun `a chat that needs an answer is read at once, and again when that is over`() {
        connected.tryEmit(1); until("the first look") { repo.state.value.loaded }
        fake.ask("q1", profile = "work", chat = "w1")
        frames.tryEmit(frame(changed("w1", "work")))
        until("the question") { waiting() == setOf("q1") }
        assertTrue(fake.calls.contains("GET /api/questions?profile=work&chat=w1"))
        fake.questions[0].status = "replied"
        frames.tryEmit(frame(changed("w1", "work", "working", null)))
        until("it is gone") { waiting().isEmpty() }
        assertTrue("q1" in repo.state.value.settled)
        // Other news of other chats asks nothing.
        val asked = fake.calls.size
        frames.tryEmit(frame(changed("w2", "work", "unseen", null))); Thread.sleep(150)
        assertEquals(asked, fake.calls.size)
    }

    @Test fun `a snooze is known after a reconnection, and so is its end`() {
        fake.ask("q1"); fake.chatState["c1"] = "snoozed"
        connected.tryEmit(1); until("the snooze") { repo.state.value.snoozed == setOf("c1") && waiting() == setOf("q1") }
        fake.chatState["c1"] = "needs_you"
        connected.tryEmit(2); until("its end") { repo.state.value.snoozed.isEmpty() }
        // And while listening.
        frames.tryEmit(frame(changed("c1", state = "snoozed", reason = null))); until("a snooze") { repo.state.value.snoozed == setOf("c1") }
        frames.tryEmit(frame(changed("c1"))); until("awake") { repo.state.value.snoozed.isEmpty() }
    }

    @Test fun `a server that does not announce questions is not asked`() {
        fake.features.clear(); fake.ask("q1")
        connected.tryEmit(1); until("the look") { repo.state.value.loaded }
        assertTrue(waiting().isEmpty()); assertTrue(fake.calls.isEmpty())
    }

    @Test fun `an answer whose reply was lost goes again with the same id and counts once`() = runBlocking {
        fake.ask("q1"); repo.refresh(); fake.loseReplies = 2
        assertEquals(AnswerResult.Taken, repo.answer(repo.state.value.waiting.getValue("q1"), "Wood chips"))
        assertEquals(3, fake.posts().size); assertEquals("one id for all", 1, fake.posts().toSet().size)
        assertEquals("Wood chips", fake.questions[0].answer)
        assertTrue(waiting().isEmpty())
    }

    @Test fun `no connection - the question stays, and the same answer tapped again keeps its id`() = runBlocking {
        fake.ask("q1"); repo.refresh(); fake.loseReplies = 3
        val q = repo.state.value.waiting.getValue("q1")
        assertEquals(AnswerResult.Failed(QuestionsRepository.OFFLINE), repo.answer(q, "Gravel"))
        assertEquals(setOf("q1"), waiting()); assertEquals(QuestionsRepository.OFFLINE, repo.state.value.notes["q1"]); assertTrue(repo.state.value.answering.isEmpty())
        assertEquals(AnswerResult.Taken, repo.answer(q, "Gravel"))
        assertEquals(1, fake.posts().toSet().size)
    }

    @Test fun `answered elsewhere - the server's words and what was answered`() = runBlocking {
        fake.ask("q1"); repo.refresh(); fake.questions[0].let { it.status = "answered"; it.answer = "Gravel" }
        val r = repo.answer(repo.state.value.waiting.getValue("q1"), "Wood chips") as AnswerResult.Settled
        assertEquals("This question was already answered.", r.closed.message); assertEquals("Gravel", r.closed.answer)
        assertTrue(waiting().isEmpty()); assertEquals("Gravel", repo.state.value.closed.getValue("q1").answer)
        repo.seen("c1"); assertTrue(repo.state.value.closed.isEmpty())
    }

    @Test fun `an answer the chat cannot take now leaves the question waiting, with the reason`() = runBlocking {
        fake.ask("q1"); repo.refresh(); fake.refuse = "shipping" to "This project is being shipped. Try again in a minute."
        val q = repo.state.value.waiting.getValue("q1")
        assertEquals(AnswerResult.Failed("This project is being shipped. Try again in a minute."), repo.answer(q, "Gravel"))
        assertEquals(setOf("q1"), waiting())
        fake.refuse = null
        assertEquals(AnswerResult.Taken, repo.answer(q, "Gravel"))
    }

    @Test fun `two taps are one answer`() = runBlocking {
        fake.ask("q1"); repo.refresh(); fake.loseReplies = 1
        val q = repo.state.value.waiting.getValue("q1")
        val all = listOf(async(Dispatchers.Default) { repo.answer(q, "Gravel") }, async(Dispatchers.Default) { repo.answer(q, "Wood chips") }).map { it.await() }
        assertEquals("$all", 1, all.count { it == AnswerResult.Taken })
        assertEquals("$all", 1, all.count { it == AnswerResult.Busy || it is AnswerResult.Settled })
    }

    @Test fun `a list read before the answer does not bring the question back`() = runBlocking {
        fake.ask("q1"); repo.refresh()
        val latch = CountDownLatch(1); fake.holdList = latch
        val late = async(Dispatchers.Default) { repo.refresh() }
        until("the list was asked") { fake.holdList == null }
        assertEquals(AnswerResult.Taken, repo.answer(repo.state.value.waiting.getValue("q1"), "Gravel"))
        latch.countDown(); late.await()
        assertTrue(waiting().isEmpty())
    }

    @Test fun `a question with nothing in it is no question`() {
        assertNull(QuestionParse.one(parseObject("""{"id":"q1","chatId":"c1","question":" ","answers":["A","B"]}""")))
        assertNull(QuestionParse.one(parseObject("""{"question":"Which?"}""")))
        val q = QuestionParse.one(parseObject("""{"id":"q1","chatId":"c1","question":"Which?","answers":["A",7,"B",""]}"""))!!
        assertEquals(listOf("A", "B"), q.answers); assertTrue(q.waiting); assertFalse(Asked("p", q.copy(status = "gone")).q.waiting)
    }
}

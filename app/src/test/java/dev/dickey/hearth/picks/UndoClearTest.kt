package dev.dickey.hearth.picks

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.KeptSend
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Undo for the waiting messages that were taken back, and for a "Not sent" message that was removed. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UndoClearTest {
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private lateinit var vm: ChatViewModel

    @Before fun setUp() {
        host.rest = { r -> if (r.headers["Upgrade"] != null) null else MockResponse.Builder().code(404).build() }
        host.session("c1", "Garden path"); host.start(); host.acceptNext(6); host.storePrompts = true
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token)); until("connected") { container.client.isConnected }
        vm = ChatViewModel(container, "c1"); until("attached") { vm.controller.state.value.attached }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private val box get() = vm.composer.value
    private val waiting get() = vm.controller.state.value.transcript.queued
    private fun prompts() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }

    /** Two messages wait behind a run, a draft is in the box, and Clear is tapped. */
    private fun clear(read: Boolean = false) {
        host.busy += "c1"; host.pushEvent("c1", parseObject("""{"type":"agent_start"}""")!!)
        until("running") { vm.controller.state.value.transcript.running }
        runBlocking { assertTrue(vm.controller.send("Water the beds")); assertTrue(vm.controller.send("Prune the hedge")) }
        until("both wait") { waiting == listOf("Water the beds", "Prune the hedge") }
        vm.text("And the gate")
        host.clearData = parseObject("""{"steering":["Water the beds","Prune the hedge"],"followUp":[],"messages":[{"mode":"steer","text":"Water the beds","images":[],"attachments":[],"mayBeRead":$read},{"mode":"steer","text":"Prune the hedge","images":[],"attachments":[]}]}""")
        vm.clearQueue()
        until("in the box") { box.text == "And the gate\n\nWater the beds\n\nPrune the hedge" }
        host.queued.remove("c1"); host.pushEvent("c1", parseObject("""{"type":"queue_update","steering":[],"followUp":[]}""")!!)
        until("the queue is empty") { waiting.isEmpty() }
    }

    @Test fun `Undo - they wait again one by one, and the box is what it was`() {
        clear(); assertNotNull(box.tookBack)
        val ids = prompts().map { it.str("id") }
        vm.undoClear(); vm.undoClear()
        until("they wait again") { waiting == listOf("Water the beds", "Prune the hedge") }
        assertEquals("And the gate", box.text); assertNull(box.tookBack)
        Thread.sleep(200)
        val again = prompts().drop(2)
        assertEquals("each once, in order", listOf("Water the beds", "Prune the hedge"), again.map { it.str("message") }); assertTrue("as new messages", again.none { it.str("id") in ids })
        until("nothing is left on the phone") { container.sendLedger.all().isEmpty() }
    }

    @Test fun `the box was changed - Undo sends nothing and leaves it alone`() {
        clear(); vm.text("Water the beds tonight"); vm.undoClear(); Thread.sleep(300)
        assertEquals("Water the beds tonight", box.text); assertEquals(2, prompts().size); assertTrue(container.sendLedger.all().isEmpty())
    }

    @Test fun `without a connection Undo says so, and the words stay in the box`() {
        clear(); val text = box.text; container.client.disconnect(); until("gone") { !container.client.isConnected }
        vm.undoClear(); until("said") { box.notice == "Not connected" }; assertEquals(text, box.text); assertNotNull(box.tookBack)
    }

    @Test fun `one Claude may have read already is not offered to go twice`() { clear(read = true); assertNull(box.tookBack); assertEquals("Claude may have read this already", box.notice) }

    @Test fun `a removed Not sent message comes back with Undo, under its own id, and does not go by itself`() {
        container.sendLedger.put(KeptSend("m-1", "c1", "c1", container.serverAddress()!!, text = "Order the hinges", state = KeptSend.UNSENT))
        fun rows() = vm.controller.state.value.transcript.unsent.map { it.text }
        until("it shows") { rows() == listOf("Order the hinges") }
        val said = java.util.concurrent.atomic.AtomicReference<Snack>()
        container.scope.launch { said.set(container.snacks.first()) }; until("somebody listens") { container.snacks.subscriptionCount.value > 0 }
        vm.removeUnsent(vm.controller.state.value.transcript.unsent.single().n)
        until("removed, and said") { rows().isEmpty() && said.get() != null }
        assertEquals("Message removed", said.get().text); assertTrue(container.sendLedger.all().isEmpty())
        said.get().undo!!.invoke()
        until("back") { rows() == listOf("Order the hinges") }; Thread.sleep(300)
        assertEquals(listOf("m-1" to KeptSend.UNSENT), container.sendLedger.all().map { it.id to it.state }); assertTrue("only Retry sends it", prompts().isEmpty())
        runBlocking { vm.controller.resendUnsent(vm.controller.state.value.transcript.unsent.single().n) }
        until("Retry sends it") { prompts().map { it.str("message") } == listOf("Order the hinges") && rows().isEmpty() }
    }
}

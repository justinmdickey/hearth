package dev.dickey.hearth.net

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PiHostClientTest {
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient()
    private lateinit var client: PiHostClient
    private val cfg get() = ServerConfig(host.address, host.token)

    @Before fun setUp() { host.start(); client = PiHostClient(http, scope, Backoff(10, 50), sleep = { delay(20) }) }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    @Test fun `connects sends bearer token and hello then reports connected`() = runBlocking {
        host.acceptNext()
        client.connect(cfg)
        eventually(what = "connected") { client.state.value == LinkState.Connected }
        val req = host.server.takeRequest()
        assertEquals("Bearer test-token", req.headers["Authorization"])
        assertEquals("/ws", req.url.encodedPath)
        val hello = host.requestsOfType("hello").single()
        assertEquals(1L, hello.long("v"))
        assertEquals("0.26.0", client.hello.value?.daemonVersion)
        assertEquals("/workspace/assistant", client.hello.value?.assistantDir)
        assertTrue(client.hello.value!!.durableSessions)
    }

    @Test fun `request is matched to its result by id`() = runBlocking {
        host.session("s1", "One"); host.acceptNext()
        client.connect(cfg)
        eventually { client.isConnected }
        val data = client.request("sessions.list")
        assertEquals(1, data.arr("sessions")!!.size)
    }

    @Test fun `a refused result becomes a ProtocolException`() = runBlocking {
        host.acceptNext(); client.connect(cfg); eventually { client.isConnected }
        val e = runCatching { client.request("nope") }.exceptionOrNull()
        assertTrue(e is ProtocolException); assertEquals("unsupported", (e as ProtocolException).code)
    }

    @Test fun `a 401 on upgrade stops retrying and says refused`() = runBlocking {
        host.rejectNext(401); client.connect(cfg)
        eventually { client.state.value == LinkState.Refused }
        delay(200)
        assertEquals(1, host.server.requestCount)
    }

    @Test fun `reconnects after the server restarts and announces it`() = runBlocking {
        host.acceptNext(2)
        client.connect(cfg)
        eventually { client.isConnected }
        val first = host.connections.get()
        host.closeAll(1012)
        eventually(what = "second connection") { host.connections.get() == first + 1 && client.isConnected }
        assertEquals(2, host.requestsOfType("hello").size)
    }

    @Test fun `requests fail fast when the link drops`() = runBlocking {
        host.acceptNext(); client.connect(cfg); eventually { client.isConnected }
        host.closeAll(1012)
        eventually { !client.isConnected }
        val e = runCatching { client.request("sessions.list") }.exceptionOrNull()
        assertTrue(e is LinkClosedException)
    }

    @Test fun `server pushes arrive on frames`() = runBlocking {
        host.acceptNext(); client.connect(cfg); eventually { client.isConnected }
        val got = kotlinx.coroutines.CompletableDeferred<Frame>()
        val job = scope.launch { got.complete(client.frames.first { it.type == "sessions.changed" }) }
        delay(100)
        host.push(kotlinx.serialization.json.buildJsonObject { put("v", 1); put("type", "sessions.changed") })
        assertEquals("sessions.changed", kotlinx.coroutines.withTimeout(3000) { got.await() }.type)
        job.cancel()
    }
    @Test fun `a reader that falls behind still gets every frame, in order`() = runBlocking {
        host.acceptNext(); client.connect(cfg); eventually { client.isConnected }
        val got = java.util.concurrent.CopyOnWriteArrayList<Long>()
        // A screen busy drawing a long chat: the first frame takes a while, and the server keeps sending.
        val job = launch(Dispatchers.Default) { client.frames.collect { f -> if (got.isEmpty()) delay(1500); f.raw.long("n")?.let { got.add(it) } } }
        delay(100)
        val total = 3000
        repeat(total) { n -> host.push(kotlinx.serialization.json.buildJsonObject { put("v", 1); put("type", "pi.event"); put("sessionId", "s1"); put("n", n) }) }
        eventually(what = "all $total frames (got ${got.size})") { got.size >= total }
        assertEquals((0 until total).map { it.toLong() }, got.toList())
        job.cancel()
    }
    @Test fun `when the network comes back the link retries at once instead of waiting out the backoff`() = runBlocking {
        val slow = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(60_000) })
        host.acceptNext(); slow.connect(cfg); eventually { slow.isConnected }
        host.closeAll()
        eventually(what = "waiting to retry") { slow.state.value is LinkState.Reconnecting }
        delay(300)   // now inside the long wait
        host.acceptNext()
        slow.networkBack()
        eventually(what = "connected again") { slow.isConnected }
        slow.disconnect()
    }

    @Test fun `an old link closing late does not fail a request on the new link`() = runBlocking {
        host.acceptNext(2); client.connect(cfg); eventually { client.isConnected }
        client.reconnectNow()
        eventually { client.isConnected }
        // The first socket's close arrives around now; a request on the second must still get its answer.
        repeat(5) { assertNotNull(client.request("sessions.list")) }
    }
}

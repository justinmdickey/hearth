package dev.dickey.hearth.feature

import dev.dickey.hearth.eventually
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.voice.BatchSttConnector
import dev.dickey.hearth.voice.RemoteStt
import dev.dickey.hearth.voice.SttEvent
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dictation follows the app's speech setting: an address transcribes the whole recording at stop. */
class DictationBatchTest {
    private val http = OkHttpClient()

    @Test fun `batch dictation records everything and transcribes once at stop`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().body("""{"text":" turn on the lights "}""").build()); server.start()
            val stt = RemoteStt(http) { SttConfig(server.url("/").toString(), "small", "sk") }
            val link = BatchSttConnector(this, stt).open()
            val seen = mutableListOf<SttEvent>()
            val job = launch { link.events.collect { seen.add(it) } }
            repeat(3) { link.audio(ByteArray(3200) { 1 }, 3200) }
            link.stop()
            eventually { seen.any { it is SttEvent.Closed } }
            job.cancel()
            assertEquals(listOf(SttEvent.Final("turn on the lights"), SttEvent.Done("turn on the lights"), SttEvent.Closed), seen)
            val r = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", r.url.encodedPath)
            assertEquals("Bearer sk", r.headers["Authorization"])
            val body = r.body!!.toByteArray()
            assertTrue("RIFF" in body.toString(Charsets.ISO_8859_1))  // a real wav went out, not the empty probe
            assertTrue(body.size > 44 + 3 * 3200)                     // every frame was kept
        }
    }

    @Test fun `a refused key surfaces as an error, not a hang`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(401).build()); server.start()
            val stt = RemoteStt(http) { SttConfig(server.url("/").toString(), "small", "sk") }
            val link = BatchSttConnector(this, stt).open()
            val seen = mutableListOf<SttEvent>()
            val job = launch { link.events.collect { seen.add(it) } }
            link.audio(ByteArray(320), 320)
            link.stop()
            eventually { seen.any { it is SttEvent.Closed } }
            job.cancel()
            val err = seen.filterIsInstance<SttEvent.Error>().single()
            assertEquals("The speech key was refused", err.message)
            assertTrue(!err.fallback)
        }
    }
}

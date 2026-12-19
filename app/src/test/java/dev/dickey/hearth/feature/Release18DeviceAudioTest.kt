package dev.dickey.hearth.feature

import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.DeviceControl
import dev.dickey.hearth.net.DeviceException
import dev.dickey.hearth.net.DevicesApi
import dev.dickey.hearth.net.FilesApi
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 1.8: the device and audio clients against the contract's answers (a local stub, never a real server). */
class Release18DeviceAudioTest {
    private val server = MockWebServer().apply { start() }
    private val cfg = ServerConfig(server.url("/").toString(), "tok")
    private val devices = DevicesApi(OkHttpClient()) { cfg }
    private val files = FilesApi(OkHttpClient()) { cfg }
    @After fun stop() = server.close()

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private val light = """{"entity_id":"light.kitchen","domain":"light","name":"Kitchen light","state":"on","display":"On · 60%","available":true,"readonly":false,
        "controls":[{"type":"toggle","on":true},{"type":"slider","key":"brightness","label":"Brightness","min":1,"max":100,"step":1,"unit":"%","value":60,"action":"turn_on","field":"brightness_pct"}],"details":[{"label":"Battery","value":"88%"}]}"""

    @Test fun `a device state parses with its controls and sends the bearer token`() = runBlocking {
        server.enqueue(json(light))
        val s = devices.get("light.kitchen")
        assertEquals("Kitchen light", s.name); assertEquals("On · 60%", s.display); assertFalse(s.readonly)
        assertTrue(s.controls[0] is DeviceControl.Toggle); assertEquals(60.0, (s.controls[1] as DeviceControl.Level).value, 0.0)
        assertEquals(listOf("Battery" to "88%"), s.details)
        val r = server.takeRequest(); assertEquals("/api/devices/light.kitchen", r.url.encodedPath); assertEquals("Bearer tok", r.headers["Authorization"])
    }

    @Test fun `an action posts action data and session and reads the new state`() = runBlocking {
        server.enqueue(json("""{"ok":true,"state":$light}"""))
        val s = devices.act("light.kitchen", "turn_on", mapOf("brightness_pct" to 40.0), "sess-1")
        assertEquals("light.kitchen", s.entityId)
        val r = server.takeRequest(); assertEquals("POST", r.method); assertEquals("/api/devices/light.kitchen/action", r.url.encodedPath)
        assertEquals("""{"action":"turn_on","data":{"brightness_pct":40},"session":"sess-1"}""", r.body!!.utf8())
    }

    @Test fun `a safety device is view only and shows no controls`() = runBlocking {
        server.enqueue(json("""{"entity_id":"lock.front_door","domain":"lock","name":"Front door","state":"locked","display":"Locked","available":true,"readonly":true,"readonly_reason":"safety","controls":[]}"""))
        val s = devices.get("lock.front_door"); assertTrue(s.readonly); assertEquals("safety", s.readonlyReason); assertTrue(s.controls.isEmpty())
    }

    @Test fun `server errors keep their code and message`() = runBlocking {
        listOf(404 to "not_found", 403 to "forbidden", 409 to "conflict", 429 to "rate_limited", 502 to "ha_unavailable").forEach { (http, code) ->
            server.enqueue(json("""{"error":"$code","message":"msg $code"}""", http))
            try { devices.get("light.x"); fail("should throw") } catch (e: DeviceException) { assertEquals(code, e.code); assertEquals("msg $code", e.message) }
        }
    }

    @Test fun `an unreachable server is offline`() = runBlocking {
        server.close()
        try { devices.get("light.kitchen"); fail("should throw") } catch (e: DeviceException) { assertEquals("offline", e.code) }
    }

    @Test fun `audio downloads, and 404 and 410 come back as their codes`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("aud").toFile()
        server.enqueue(MockResponse.Builder().code(200).body("RIFFdata").build())
        val f = java.io.File(dir, "a.wav"); assertEquals(200, files.download("briefing.wav", f)); assertEquals("RIFFdata", f.readText())
        assertEquals("/api/files/briefing.wav", server.takeRequest().url.encodedPath)
        server.enqueue(MockResponse.Builder().code(404).body("file not found").build()); assertEquals(404, files.download("missing.mp3", java.io.File(dir, "b")))
        server.enqueue(MockResponse.Builder().code(410).body("deleted").build()); assertEquals(410, files.download("gone.mp3", java.io.File(dir, "c")))
        server.enqueue(MockResponse.Builder().code(200).body("x".repeat(200)).build()); assertEquals(-1, files.download("big.wav", java.io.File(dir, "d"), maxBytes = 100))
    }
}

package dev.dickey.hearth.feature.sealed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64

class SealedFrameTest {
    private val text = File("src/main/assets/sealed/frame.json").readText()
    private val frame = PageFrame.read(text)!!
    private val theme = PageTheme(true, PageTheme.NAMES.associateWith { "#112233" })

    @Test fun `the frame in the app is one it knows`() { assertEquals(PageFrame.KNOWN, frame.number); assertEquals(PageFrame.POLICY, frame.policy) }

    @Test fun `a frame with another policy or number is not used`() {
        assertNull(PageFrame.read(text.replace("connect-src 'none'", "connect-src *")))
        assertNull(PageFrame.read(text.replace("\"frame\":1", "\"frame\":2")))
        val open = Json.parseToJsonElement(text) as JsonObject
        assertNull(PageFrame.read(JsonObject(open + ("draftPolicy" to open.getValue("policy"))).toString()))
        assertNull(PageFrame.read("not json"))
    }

    @Test fun `the start cannot leave its attribute`() {
        val doc = frame.document(PageStart(theme, true, false, """{"s":"\"><script>x</script>&quot;"}""", "\"><b>"), "<p>Block</p>")
        val attr = doc.substringAfter("name=\"hearth-start\" content=\"").substringBefore('"')
        assertFalse('<' in attr || '>' in attr)
        val back = Json.parseToJsonElement(attr.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")) as JsonObject
        assertEquals("""{"s":"\"><script>x</script>&quot;"}""", back["state"].toString())
        assertEquals(setOf("v", "draft", "theme", "calm", "state", "title"), back.keys)
        assertTrue(doc.endsWith("<body><p>Block</p></body></html>"))
    }

    @Test fun `a draft holds nothing of the block and only the frame's scripts may run in it`() {
        val doc = frame.document(PageStart(theme, false, true, null, ""), "<script>evil</script>")
        assertFalse("evil" in doc)
        val sums = Regex("<script>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).findAll(doc).map { "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.groupValues[1].toByteArray())) + "'" }.toList()
        assertEquals(2, sums.size)
        assertEquals("script-src " + sums.joinToString(" "), frame.draftPolicy.split("; ")[1])
    }

    @Test fun `the header carries the sandbox and never a same origin`() {
        val h = Walls.headers(frame.policy)
        assertTrue(h.getValue("Content-Security-Policy").startsWith("sandbox allow-scripts; default-src 'none';"))
        assertFalse(h.values.any { "allow-same-origin" in it || "allow-top-navigation" in it || "allow-popups" in it || "unsafe-eval" in it })
        assertEquals("()", h["Connection-Allowlist"]); assertEquals("no-store", h["Cache-Control"]); assertEquals("off", h["X-DNS-Prefetch-Control"])
        assertTrue(h.values.none { '\n' in it })
    }

    @Test fun `the document is given once and every other request gets nothing`() {
        val a = Walls.address()
        assertTrue(Regex("https://[0-9a-f]{32}\\.invalid/").matches(a)); assertNotEquals(a, Walls.address())
        assertEquals(Walls.Answer.Page, Walls.answer(a, a, mainFrame = true, get = true, served = false))
        assertEquals(Walls.Answer.Nothing, Walls.answer(a, a, mainFrame = true, get = true, served = true))
        assertEquals(Walls.Answer.Nothing, Walls.answer(a, a, mainFrame = true, get = false, served = false))
        assertEquals(Walls.Answer.Nothing, Walls.answer(a, a, mainFrame = false, get = true, served = false))
        assertEquals(Walls.Answer.Nothing, Walls.answer("data:text/html,x", a, mainFrame = true, get = true, served = false))
        assertEquals(Walls.Answer.Local, Walls.answer("data:image/png;base64,x", a, mainFrame = false, get = true, served = true))
        for (u in listOf("https://example.com/", "http://127.0.0.1:1/", "file:///x", "content://x", "about:srcdoc", "ftp://x")) assertEquals(Walls.Answer.Nothing, Walls.answer(u, a, false, true, true))
    }

    @Test fun `the guard takes every way out that has no switch`() {
        for (name in listOf("RTCPeerConnection", "webkitRTCPeerConnection", "WebTransport", "WebSocket", "EventSource", "Worker", "SharedWorker", "sendBeacon", "serviceWorker")) assertTrue(name, "\"$name\"" in Walls.GUARD)
        assertNotNull(frame)
    }

    @Test fun `androidx webkit stays in its one file`() {
        val users = File("src/main/java").walkTopDown().filter { it.extension == "kt" && "import androidx.webkit" in it.readText() }.map { it.name }.toList()
        assertEquals(listOf("SealKit.kt"), users)
    }

    @Test fun `no web view of the app lets a dead page end the app`() {
        val missing = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.filter { f -> f.readText().let { Regex("[ :]WebViewClient\\(\\)").findAll(it).count() > Regex("override fun onRenderProcessGone").findAll(it).count() } }.map { it.name }.toList()
        assertEquals(emptyList<String>(), missing)
    }
}

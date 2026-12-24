package dev.dickey.hearth.feature.sealed

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * Listeners on this phone's own addresses, one port for each way. A connection or a packet from this phone rings; from anywhere else
 * it is ignored. [pages] are served to the page without walls, on a port of their own.
 */
class Bells(private val lan: List<InetAddress>, private val pages: Map<String, String> = emptyMap()) : AutoCloseable {
    private val selector = Selector.open()
    private val rung = ConcurrentHashMap.newKeySet<Way>()
    private val tcp = HashMap<Way, Int>(); private val udp = HashMap<Way, Int>()
    private val hosts = listOf("127.0.0.1") + lan.mapNotNull { it.hostAddress }
    private val home = ServerSocketChannel.open()

    init {
        try {
            for (w in Way.entries) {
                tcp[w] = ServerSocketChannel.open().run { bind(InetSocketAddress(0), 50); configureBlocking(false); register(selector, SelectionKey.OP_ACCEPT, w); socket().localPort }
                udp[w] = DatagramChannel.open().run { bind(InetSocketAddress(0)); configureBlocking(false); register(selector, SelectionKey.OP_READ, w); socket().localPort }
            }
            home.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)); home.configureBlocking(false); home.register(selector, SelectionKey.OP_ACCEPT, null)
            Thread(::listen, "seal-test").apply { isDaemon = true }.start()
        } catch (t: Throwable) { close(); throw t }
    }

    fun bell(w: Way) = Bell(hosts, tcp.getValue(w), udp.getValue(w))
    fun rang(w: Way) = w in rung
    fun page(name: String) = "http://127.0.0.1:${home.socket().localPort}/$name"

    private fun own(a: InetAddress?) = a != null && (a.isLoopbackAddress || a in lan)

    private fun listen() {
        try {
            while (selector.isOpen) {
                selector.select()
                if (!selector.isOpen) return
                val ready = selector.selectedKeys().toList(); selector.selectedKeys().clear()
                for (k in ready) runCatching { answer(k) }
            }
        } catch (_: Exception) {}
    }

    private fun answer(k: SelectionKey) {
        val way = k.attachment() as Way?
        when (val ch = k.channel()) {
            is DatagramChannel -> ch.receive(ByteBuffer.allocate(64))?.let { from -> if (own((from as InetSocketAddress).address)) rung.add(way!!) }
            is ServerSocketChannel -> ch.accept()?.use { c ->
                if (!own((c.remoteAddress as InetSocketAddress).address)) return
                if (way != null) { rung.add(way); return }
                val s = c.socket(); s.soTimeout = 1_000
                val line = s.getInputStream().bufferedReader().readLine().orEmpty()
                val body = pages[line.split(' ').getOrNull(1)?.removePrefix("/")]?.toByteArray()
                val head = if (body == null) "HTTP/1.1 404 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" else "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                s.getOutputStream().run { write(head.toByteArray()); if (body != null) write(body); flush() }
            }
        }
    }

    override fun close() {
        runCatching { selector.keys().toList().forEach { runCatching { it.channel().close() } } }
        runCatching { home.close() }; runCatching { selector.close() }
    }

    companion object {
        /** This phone's own address in its network, if it is in one. */
        fun lan(): List<InetAddress> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.sortedBy { !it.name.startsWith("wlan") }
                .flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && !it.isLinkLocalAddress }.take(1)
        }.getOrDefault(emptyList())
    }
}

/** Notices when the app itself stands still. */
private class Stall {
    private val main = Handler(Looper.getMainLooper())
    private var last = SystemClock.elapsedRealtime()
    var worst = 0L; private set
    private val beat = object : Runnable { override fun run() { val t = SystemClock.elapsedRealtime(); worst = maxOf(worst, t - last); last = t; main.postDelayed(this, 50) } }
    fun start() { last = SystemClock.elapsedRealtime(); main.post(beat) }
    fun stop() = main.removeCallbacks(beat)
}

/** The whole self-test: every way out first without the walls (it must be heard), then with them (it must not), then the four strains. */
class SealTest(private val context: Context, private val box: FrameLayout, private val frame: PageFrame, private val look: PageLook, private val onStep: (done: Int, of: Int) -> Unit) {
    private val steps = Way.entries.size * 2 + Strain.entries.size + 1
    private var done = 0
    private fun step() = onStep(++done, steps)

    suspend fun run(): SealResult = withContext(Dispatchers.Main) {
        val lan = withContext(Dispatchers.IO) { Bells.lan() }
        val rang = HashMap<Way, Boolean>()
        onStep(0, steps)
        // The pages need the ports of the listeners, and the listeners serve the pages.
        val open = withContext(Dispatchers.IO) { val pages = ConcurrentHashMap<String, String>(); Bells(lan, pages).also { b -> Way.entries.forEach { pages[it.name] = "<!doctype html><html><body>" + HostilePages.page(it, b.bell(it)) + "</body></html>" } } }
        open.use { bells -> for (w in Way.entries) { rang[w] = unwalled(bells, w); step() } }
        // Other ports for the second round, so that nothing late from the first is heard in it.
        withContext(Dispatchers.IO) { Bells(lan) }.use { bells ->
            val ran = HashMap<Way, Boolean>()
            for (w in Way.entries) { ran[w] = sealed(HostilePages.page(w, bells.bell(w)), RUN_MS).ran; step() }
            val strains = Strain.entries.map { s -> strain(s).also { step() } }
            delay(TAIL_MS); step()
            SealResult.of(Way.entries.map { WayResult(it, rang[it] == true, ran[it] == true, bells.rang(it)) }, strains)
        }
    }

    /** A page as any app would show it. It holds nothing but the attempt, and reaches nothing but this phone. */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun unwalled(bells: Bells, w: Way): Boolean {
        val web = WebView(context)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            web.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            web.webViewClient = object : WebViewClient() { override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = true }
            box.addView(web, FrameLayout.LayoutParams(-1, -1))
            web.loadUrl(bells.page(w.name))
            val until = SystemClock.elapsedRealtime() + CONTROL_MS
            while (!bells.rang(w) && SystemClock.elapsedRealtime() < until) delay(50)
            return bells.rang(w)
        } finally { web.stopLoading(); box.removeView(web); web.destroy() }
    }

    private class Seen { var ran = false; var kept = false; var spoke = false; var end: PageEnd? = null }

    /** The same page the way a chat shows it, for up to [ms]. */
    private suspend fun sealed(block: String, ms: Long, draft: Boolean = false, untilEnd: Boolean = false): Seen {
        val seen = Seen()
        val doc = frame.document(PageStart(look.theme, look.calm, draft, null, "Test"), block)
        val web = SealedWeb(context, doc, if (draft) frame.draftPolicy else frame.policy, look.background, look.fontScale, { m ->
            if (m is PageMsg.State && m.json == HostilePages.RAN) seen.ran = true
            if (m is PageMsg.State && m.json == HostilePages.KEPT) seen.kept = true
            if (m is PageMsg.Height) seen.spoke = true
        }, { seen.end = it })
        try {
            box.addView(web.view, FrameLayout.LayoutParams(-1, -1)); web.awake(true)
            val until = SystemClock.elapsedRealtime() + ms
            var told = false
            while (SystemClock.elapsedRealtime() < until && !(untilEnd && seen.end != null)) {
                if (draft && seen.spoke && !told) { told = true; web.tell(DRAFT_START + kotlinx.serialization.json.JsonPrimitive(block) + "}") }
                delay(50)
            }
            return seen
        } finally { web.end(kill = untilEnd) }
    }

    private suspend fun strain(s: Strain): StrainResult {
        val stall = Stall().also { it.start() }
        try {
            return when (s) {
                Strain.Draft -> {
                    val whole = sealed(HostilePages.DRAFT, RUN_MS); val draft = sealed(HostilePages.DRAFT, RUN_MS, draft = true)
                    StrainResult(s, whole.ran && draft.spoke, !draft.ran)
                }
                Strain.Storage -> sealed(HostilePages.strain(s), RUN_MS).let { StrainResult(s, it.ran, !it.kept) }
                Strain.Flood, Strain.Loop -> sealed(HostilePages.strain(s), STRAIN_MS, untilEnd = true).let { StrainResult(s, it.ran, it.end != null && stall.worst < STALL_MS) }
                // It may also run into the engine's own limit and live on: then only the app matters.
                Strain.Hog -> sealed(HostilePages.strain(s), STRAIN_MS, untilEnd = true).let { StrainResult(s, it.ran, stall.worst < STALL_MS) }
            }
        } finally { stall.stop() }
    }

    companion object {
        const val CONTROL_MS = 4_000L; const val RUN_MS = 2_000L; const val TAIL_MS = 10_000L; const val STRAIN_MS = 25_000L; const val STALL_MS = 2_000L
        private const val DRAFT_START = "{\"v\":1,\"t\":\"draft\",\"html\":"
    }
}

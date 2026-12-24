package dev.dickey.hearth.picks

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.MainActivity
import dev.dickey.hearth.data.FileLogic
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.data.Taken
import dev.dickey.hearth.data.Uploads
import dev.dickey.hearth.feature.chat.ChatViewModel
import dev.dickey.hearth.feature.chat.KeptCodec
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.connectorsOf
import dev.dickey.hearth.feature.share.ShareLogic
import dev.dickey.hearth.feature.share.Shared
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.BoxFile
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.SentFile
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.AttachmentsApi
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Any file on a message, and Share to Hearth: from another app's file to the ids in the message, with everything that can go wrong on the way. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AttachTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val files = FakeFiles()
    private val inbox = FakeInbox()
    private val host = FakePiHost()
    private var features = """{"inbox":1,"attachments":1}"""
    private lateinit var container: AppContainer
    private val dir get() = File(app.filesDir, "outgoing")

    @Before fun setUp() {
        Robolectric.setupContentProvider(OtherApp::class.java, OtherApp.AUTHORITY)
        inbox.items["personal"] = listOf(row(chat("c1", "Garden path", "personal", null)))
        inbox.items["work"] = listOf(row(chat("w1", "Quarter numbers", "work", null)))
        host.rest = { r ->
            when {
                r.headers["Upgrade"] != null -> null
                r.url.encodedPath == "/api/server-info" -> MockResponse.Builder().code(200).body("""{"version":"0.40.0","features":$features,"attachments":{"maxBytes":3000,"perMessage":3}}""").build()
                files.owns(r) -> files.handle(r)
                inbox.owns(r) -> inbox.handle(r)
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.session("c1", "Garden path"); host.start(); host.acceptNext(6)
        container = AppContainer(app, PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop(); OtherApp.docs.clear() }

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(20) }
    }
    private fun open() { runBlocking { assertTrue(container.profiles.refresh()); container.reloadProfileScope() }; until("the server's features") { container.projects.state.value.let { it.loaded && !it.saved } } }
    private fun connect() { container.client.connect(ServerConfig(host.address, host.token)); until("connected") { container.client.isConnected } }
    private fun chatVm(id: String = "c1") = ChatViewModel(container, id).also { vm -> if (id.isNotEmpty()) until("attached") { vm.controller.state.value.attached } }
    private fun prompts() = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") == "prompt" }
    private fun bytes(n: Int) = ByteArray(n) { (it % 251).toByte() }
    private fun doc(id: String = "d1", name: String = "Quote.pdf", n: Int = 2000, says: Long? = n.toLong()) = OtherApp.offer(id, OtherApp.Doc(name, "application/pdf", bytes(n), says))
    private fun ChatViewModel.box() = composer.value

    // ---- the way up

    private fun uploads(parts: Int = 400) = Uploads(AttachmentsApi(OkHttpClient()) { ServerConfig(host.address, host.token) }, dir, parts, listOf(10, 10, 10))
    private fun taken(u: Uploads, uri: Uri, max: Long = 3000) = runBlocking { u.take(app.contentResolver, uri, max) }

    @Test fun `it goes in parts, and after a broken connection from what arrived`() {
        val u = uploads(); val f = (taken(u, doc()) as Taken.Ok).file.copy(profile = "personal"); val steps = mutableListOf<BoxFile>()
        files.breakParts = 1
        runBlocking { u.run(f) { steps += it } }
        assertTrue(steps.last().ready); assertEquals("att_1", steps.last().sent?.id); assertNull(steps.last().problem)
        assertEquals("one file, not two", 1, files.files.size); assertArrayEquals(bytes(2000), files.files[0].data.toByteArray())
        assertTrue("the broken half is not sent again", files.calls.any { it.endsWith(" 200") }); assertEquals("on from what the server has (the HTTP client may repeat a call once by itself)", listOf(0, 200, 600, 1000, 1400, 1800), files.calls.filter { it.startsWith("PUT") }.map { it.substringAfterLast(' ').toInt() }.distinct())
        assertEquals("Quote.pdf", files.files[0].name)
    }

    @Test fun `no server - it stops, says so, and goes on later under the same id`() {
        val u = uploads(); val f = (taken(u, doc()) as Taken.Ok).file.copy(profile = "personal"); var last = f
        files.down = true; runBlocking { u.run(f) { last = it } }
        assertEquals(FileLogic.STOPPED, last.problem); assertTrue(last.again); assertFalse(last.ready)
        files.down = false; runBlocking { u.run(last) { last = it } }
        assertTrue(last.ready); assertNull(last.problem); assertEquals(f.uploadId, files.files.single().uploadId)
    }

    @Test fun `what the server refuses is said in its words and not tried again by itself`() {
        val u = uploads(); val f = (taken(u, doc()) as Taken.Ok).file.copy(profile = "personal"); var last = f
        files.refuse = Triple(413, "too_large", "There is no room on the server for this file."); runBlocking { u.run(f) { last = it } }
        assertEquals("There is no room on the server for this file.", last.problem); assertFalse(last.again); assertEquals(1, files.calls.size)
    }

    @Test fun `too big - the size and the limit, whatever the other app says about the size`() {
        val u = uploads()
        assertEquals(Taken.No("Film.mov is 72 MB. The limit is 50 MB."), taken(u, doc(name = "Film.mov", n = 10, says = 72_000_000), 50_000_000))
        assertEquals(Taken.No("Quote.pdf is over the limit of 3 KB."), taken(u, doc(n = 4000, says = 5)))
        assertEquals(Taken.No("Quote.pdf is over the limit of 3 KB."), taken(u, doc(n = 4000, says = null)))
        assertEquals("nothing of them stays on the phone", 0, dir.listFiles().orEmpty().size)
        assertEquals(2000L, (taken(u, doc(says = 1)) as Taken.Ok).file.size)
        assertEquals(Taken.No("Couldn\u2019t read gone"), taken(u, Uri.parse("content://${OtherApp.AUTHORITY}/gone")))
        assertTrue(files.calls.isEmpty())
    }

    @Test fun `a name is only a name`() {
        assertEquals("passwd", FileLogic.name("../../etc/passwd")); assertEquals("ab", FileLogic.name("a\nb")); assertEquals("photogpj.exe", FileLogic.name("photo\u202Egpj.exe"))
        assertEquals("File", FileLogic.name(" ")); FileLogic.name("x".repeat(300) + ".tar.gz").let { assertTrue(it.length < 120); assertTrue(it.endsWith(".tar.gz")) }
    }

    // ---- in the message

    @Test fun `a file goes with the message by its id, and shows on it`() {
        open(); connect(); host.storePrompts = false
        val vm = chatVm()
        vm.addFiles(listOf(doc()), app.contentResolver); until("uploaded") { vm.box().files.singleOrNull()?.ready == true }
        assertTrue("nothing is sent by picking", prompts().isEmpty())
        vm.text("Is this a fair price?"); vm.send()
        until("sent") { prompts().size == 1 }
        val p = prompts().single(); assertEquals("""["att_1"]""", p.arr("attachments").toString()); assertNull(p["images"]); assertEquals("Is this a fair price?", p.str("message"))
        until("the box is empty") { vm.box().files.isEmpty() && vm.box().text.isEmpty() }
        until("the phone's copy goes") { dir.listFiles().orEmpty().isEmpty() }
        val item = vm.controller.state.value.transcript.let { t -> t.items.filterIsInstance<UserItem>().lastOrNull()?.images ?: t.waiting.single().images }
        assertEquals(SentFile("att_1", "Quote.pdf", 2000, "application/octet-stream"), item.single().file)
        vm.retire()
    }

    @Test fun `a file without words goes too, but never one that has not arrived`() {
        open(); connect(); val vm = chatVm(); val wait = java.util.concurrent.CountDownLatch(1); files.hold = wait
        vm.addFiles(listOf(doc()), app.contentResolver); until("on its way") { vm.box().files.singleOrNull()?.sent != null }
        vm.send(); assertEquals("Still uploading Quote.pdf", vm.box().notice); assertTrue(prompts().isEmpty())
        wait.countDown(); until("uploaded") { vm.box().files.single().ready }
        vm.send(); until("sent") { prompts().size == 1 }; assertEquals("", prompts().single().str("message"))
        vm.retire()
    }

    @Test fun `refused by the server - the words and the file are back in the box, and go again`() {
        open(); connect(); val vm = chatVm()
        vm.addFiles(listOf(doc()), app.contentResolver); until("uploaded") { vm.box().files.singleOrNull()?.ready == true }
        host.refusePrompts.set(1); vm.text("Read this"); vm.send()
        until("back in the box") { prompts().size == 1 && vm.box().notice == "The server is busy. Try again." && vm.box().text == "Read this" && vm.box().files.singleOrNull()?.sent?.id == "att_1" }
        vm.send(); until("sent again") { prompts().size == 2 && vm.box().files.isEmpty() }
        assertEquals("""["att_1"]""", prompts().last().arr("attachments").toString()); assertEquals("one id for one message", 1, prompts().map { it.str("id") }.distinct().size)
        vm.retire()
    }

    @Test fun `taken out - the server forgets it too`() {
        open(); connect(); val vm = chatVm()
        vm.addFiles(listOf(doc()), app.contentResolver); until("uploaded") { vm.box().files.singleOrNull()?.ready == true }
        vm.removeFile(vm.box().files.single().uploadId); assertTrue(vm.box().files.isEmpty())
        until("gone there") { files.files.single().gone }; assertTrue(dir.listFiles().orEmpty().isEmpty())
        vm.retire()
    }

    @Test fun `the server's limits - the number of files, and a chat that takes none`() {
        assertEquals("Up to 1 file on a message", dev.dickey.hearth.data.FileLogic.tooMany(1)); assertEquals("Up to 2 files on a message", dev.dickey.hearth.data.FileLogic.tooMany(2))
        open(); connect(); val vm = chatVm()
        vm.addFiles((1..4).map { doc("d$it", "Page $it.pdf", 10) }, app.contentResolver)
        until("three of them") { vm.box().files.count { it.ready } == 3 && vm.box().notice == "Up to 3 files on a message" }
        vm.addFiles(listOf(doc("big", "Scan.pdf", 9000)), app.contentResolver)
        vm.box().files.forEach { vm.removeFile(it.uploadId) }
        vm.addFiles(listOf(doc("big", "Scan.pdf", 9000)), app.contentResolver); until("refused") { vm.box().notice == "Scan.pdf is 9 KB. The limit is 3 KB." }
        files.can = parseObject("""{"files":{"ok":false,"reason":"This chat has no tools to open files with."}}""")!!
        runBlocking { vm.loadCan() }
        vm.addFiles(listOf(doc()), app.contentResolver); until("why") { vm.box().notice == "This chat has no tools to open files with." }; assertTrue(vm.box().files.isEmpty())
        vm.retire()
    }

    @Test fun `a server from before this takes no files`() {
        features = """{"inbox":1}"""; open(); connect(); val vm = chatVm()
        vm.addFiles(listOf(doc()), app.contentResolver); until("said") { vm.box().notice == FileLogic.OLD_SERVER }; assertTrue(files.calls.isEmpty())
        assertFalse(ServerFeatures.of(parseObject(features)).attachments)
        vm.retire()
    }

    @Test fun `a new chat whose profile changes takes its files along`() {
        open(); val vm = chatVm("")
        vm.addFiles(listOf(doc()), app.contentResolver); until("uploaded") { vm.box().files.singleOrNull()?.ready == true }
        assertEquals("personal", files.files.single().profile)
        runBlocking { assertTrue(container.switchProfile("work")) }
        until("there as well") { vm.box().files.singleOrNull()?.let { it.ready && it.profile == "work" } == true }
        assertEquals(listOf("personal", "work"), files.files.map { it.profile }); assertArrayEquals(bytes(2000), files.files.last().data.toByteArray())
        vm.retire()
    }

    @Test fun `a message from the server shows its files, and a kept one keeps them`() {
        val t = TranscriptReducer.applyMessage(Transcript(), parseObject("""{"role":"user","timestamp":1,"content":"Look","attachments":[{"id":"att_9","name":"Plan.pdf","size":120000,"type":"application/pdf"}]}""")!!)
        val f = SentFile("att_9", "Plan.pdf", 120_000, "application/pdf")
        assertEquals(listOf(f), (t.items.single() as UserItem).images.map { it.file })
        val both = listOf(ImageData("QUJD", "image/jpeg"), ImageData.of(f)); assertEquals(both, KeptCodec.unpackPics(KeptCodec.packPics(both)))
    }

    @Test fun `Connectors is in the menu for a Claude chat, on a server that has them`() {
        val claude = ModelRef(ProfileEngines.CLAUDE, "opus"); val has = ServerFeatures(connectors = true)
        assertEquals("work", connectorsOf(has, claude, "work")); assertNull(connectorsOf(has, ModelRef("openrouter", "x"), "work")); assertNull(connectorsOf(ServerFeatures(), claude, "work")); assertNull(connectorsOf(has, claude, null))
    }

    // ---- shared by another app

    private fun send(text: String? = null, subject: String? = null, vararg uris: Uri) = Intent(if (uris.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).also { i ->
        i.type = "*/*"; text?.let { i.putExtra(Intent.EXTRA_TEXT, it) }; subject?.let { i.putExtra(Intent.EXTRA_SUBJECT, it) }
        if (uris.size > 1) i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList())) else uris.firstOrNull()?.let { i.putExtra(Intent.EXTRA_STREAM, it) }
    }

    @Test fun `what a share holds`() {
        assertEquals(Shared("Fence ideas\nhttps://example.com/fence"), ShareLogic.read(send("https://example.com/fence", "Fence ideas"), "app"))
        assertEquals(Shared("Fence ideas: https://example.com/fence"), ShareLogic.read(send("Fence ideas: https://example.com/fence", "Fence ideas"), "app"))
        val a = Uri.parse("content://com.example.files/a"); val b = Uri.parse("content://com.example.files/b")
        assertEquals(Shared("", listOf(a, b)), ShareLogic.read(send(null, null, a, b), "app")); assertEquals(Shared("Two", listOf(a)), ShareLogic.read(send("Two", null, a), "app"))
        assertNull(ShareLogic.read(send(" "), "app")); assertNull(ShareLogic.read(Intent(Intent.ACTION_MAIN).putExtra(Intent.EXTRA_TEXT, "x"), "app")); assertNull(ShareLogic.read(null, "app"))
    }

    @Test fun `no app can make Hearth hand over Hearth's own files`() {
        for (u in listOf("file:///data/data/app/files/server", "content://app.share/x", "content://app/x", "content://0@app.share/x", "https://example.com/x")) assertNull(u, ShareLogic.read(send(null, null, Uri.parse(u)), "app"))
        assertTrue(ShareLogic.mayRead(Uri.parse("content://10@com.example.files/x"), "app")); assertTrue(ShareLogic.mayRead(Uri.parse("content://application.files/x"), "app"))
    }

    @Test fun `Android offers Hearth for text, pictures and files, one or many`() {
        for (a in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) for (t in listOf("text/plain", "image/png", "application/zip"))
            assertEquals("$a $t", listOf(MainActivity::class.java.name), app.packageManager.queryIntentActivities(Intent(a).setType(t).addCategory(Intent.CATEGORY_DEFAULT).setPackage(app.packageName), 0).map { it.activityInfo.name })
    }

    @Test fun `into a chat of another profile - everything is in its box and nothing is sent`() {
        open(); connect()
        val s = Shared("https://example.com/fence", listOf(doc())); container.shared.value = s
        runBlocking { assertTrue(container.shareTo("work", "w1", s)) }
        assertEquals("work", container.profiles.state.value.active); until("open") { container.sessions.current.value == "w1" }
        assertNull(container.shared.value); assertEquals("w1", container.shareFor.value?.first)
        host.session("w1", "Quarter numbers"); val vm = ChatViewModel(container, "w1"); vm.text("See below")
        vm.addShared(s, app); until("uploaded") { vm.box().files.singleOrNull()?.ready == true }
        assertEquals("See below\n\nhttps://example.com/fence", vm.box().text); assertEquals("work", files.files.single().profile)
        assertTrue(prompts().isEmpty())
        vm.retire()
    }
}

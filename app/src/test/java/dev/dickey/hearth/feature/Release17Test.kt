package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.FakeLibrary
import dev.dickey.hearth.data.LibraryLogic
import dev.dickey.hearth.data.LibraryRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.library.FileKind
import dev.dickey.hearth.feature.library.ViewerLogic
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.LibraryApi
import dev.dickey.hearth.net.LibraryException
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.artifactId
import dev.dickey.hearth.notify.NotifyLogic
import dev.dickey.hearth.ui.components.HearthTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.7: the Artifacts tab and the Files page against a fake server that follows hearth-17-contract.md. */
class Release17Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val lib: FakeLibrary get() = host.library
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var api: LibraryApi
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1, 2, 3)

    @Before fun setUp() {
        host.start()
        val cfg = ServerConfig(host.address, host.token)
        api = LibraryApi(OkHttpClient(), server = { cfg })
        fun art(n: Int, title: String, pinned: Boolean = false, auto: Pair<String, String>? = null) =
            FakeLibrary.Art(artifactId("s1", "m$n", 0), title, "2026-12-%02dT10:00:00.000Z".format(n), pinned, "s1", "m$n", auto, "<html><body>$title</body></html>")
        listOf(art(1, "Cabin cost splitter"), art(2, "Seed starting calendar"), art(3, "Weekly power report", auto = "weekly-report" to "Sunday report"), art(4, "paint colour picker"), art(5, "Bike gear ratio chart", pinned = true))
            .forEach { lib.artifacts.add(it) }
        lib.files.add(FakeLibrary.Fil("invite.png", "2026-12-18T10:00:00.000Z", png, "image/png"))
        lib.files.add(FakeLibrary.Fil("sub/guests.csv", "2026-12-17T10:00:00.000Z", "a,b\n1,2\n".toByteArray(), "text/csv", session = "s1", message = "m2"))
        lib.files.add(FakeLibrary.Fil("power-week-50.pdf", "2026-12-13T10:00:00.000Z", ByteArray(88_000), "application/pdf", automation = "weekly-report" to "Sunday report"))
        lib.files.add(FakeLibrary.Fil("photo.jpg", "2026-12-12T10:00:00.000Z", ByteArray(20_000), "image/jpeg"))
        lib.files.add(FakeLibrary.Fil("big.jpg", "2026-12-11T10:00:00.000Z", ByteArray(400_000), "image/jpeg"))
    }

    @After fun tearDown() { scope.cancel(); host.stop() }

    private fun repo(undoMs: Long = 300, dir: java.io.File? = null) = LibraryRepository(api, scope, dir, null, undoMs)

    // ---- ids ----

    @Test fun `an artifact id is a_ and 16 hex, stable, and different per block`() {
        val id = artifactId("982", "1177", 0)
        assertTrue(Regex("a_[0-9a-f]{16}").matches(id))
        assertEquals(id, artifactId("982", "1177", 0))
        assertNotEquals(id, artifactId("982", "1177", 1)); assertNotEquals(id, artifactId("982", "1178", 0)); assertNotEquals(id, artifactId("983", "1177", 0))
        // sha256("982:1177:0") computed independently of the app
        val want = "a_" + java.security.MessageDigest.getInstance("SHA-256").digest("982:1177:0".toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        assertEquals(want, id)
    }

    @Test fun `artifact blocks are numbered like the server numbers them`() {
        val text = "one\n\n```artifact First\n<p>a</p>\n```\n\ntwo\n\n```artifact Second\n<p>b</p>\n```\n\n```kotlin\nx\n```"
        val a = Markdown.parse(text).filterIsInstance<MdBlock.Artifact>()
        assertEquals(listOf("First" to 0, "Second" to 1), a.map { it.title to it.index })
    }

    // ---- the API ----

    @Test fun `the artifact list pages, pins first, sorts and searches`() = runBlocking {
        val first = api.artifacts(limit = 2)
        assertEquals(2, first.items.size); assertEquals("Bike gear ratio chart", first.items[0].title); assertTrue(first.items[0].pinned); assertEquals("2", first.next)
        val second = api.artifacts(limit = 2, cursor = first.next)
        assertEquals(2, second.items.size); assertEquals("4", second.next)
        assertNull(api.artifacts(limit = 2, cursor = "4").next)
        assertEquals(listOf("Bike gear ratio chart", "Cabin cost splitter", "paint colour picker", "Seed starting calendar", "Weekly power report"), api.artifacts(sort = LibSort.Name).items.map { it.title })
        val byAuto = api.artifacts(q = "sunday").items.single()
        assertEquals("Weekly power report", byAuto.title); assertEquals("Sunday report", byAuto.automation?.name); assertEquals("weekly-report", byAuto.automation?.id)
        assertEquals("s1", byAuto.session); assertEquals("m3", byAuto.message)
        assertTrue(api.artifacts(q = "zebra").items.isEmpty())
    }

    @Test fun `a bad list request is a plain error`() = runBlocking {
        try { api.artifacts(limit = 500); fail("no error") } catch (e: LibraryException) { assertEquals(400, e.status); assertEquals("bad limit", e.message) }
    }

    @Test fun `the page is fetched, and a deleted one is 410 gone`() = runBlocking {
        val id = lib.artifacts[0].id
        assertTrue(api.artifactHtml(id).contains("Cabin cost splitter"))
        api.deleteArtifact(id); api.deleteArtifact(id) // idempotent
        try { api.artifactHtml(id); fail("no error") } catch (e: LibraryException) { assertTrue(e.gone) }
        try { api.artifactHtml("a_0000000000000000"); fail("no error") } catch (e: LibraryException) { assertEquals(404, e.status) }
        assertFalse(api.artifacts().items.any { it.id == id })
        val withDeleted = api.artifacts(session = "s1", message = "m1", deleted = true).items.single()
        assertTrue(withDeleted.deleted)
    }

    @Test fun `rename and pin an artifact, and a deleted one cannot be changed`() = runBlocking {
        val id = lib.artifacts[1].id
        val r = api.patchArtifact(id, title = "Seeds", pinned = true)
        assertEquals("Seeds", r.title); assertTrue(r.pinned)
        try { api.patchArtifact(id); fail("no error") } catch (e: LibraryException) { assertEquals(400, e.status) }
        api.deleteArtifact(id)
        try { api.patchArtifact(id, title = "x"); fail("no error") } catch (e: LibraryException) { assertTrue(e.gone) }
    }

    @Test fun `files list with type, mime, size and who made them`() = runBlocking {
        val items = api.files().items
        assertEquals("invite.png", items[0].name)
        val csv = items.first { it.path == "sub/guests.csv" }
        assertEquals("csv", csv.type); assertEquals("text/csv", csv.mime); assertEquals(8, csv.size); assertEquals("m2", csv.message)
        assertEquals("Sunday report", items.first { it.name == "power-week-50.pdf" }.automation?.name)
        assertEquals("big.jpg", api.files(sort = LibSort.Size).items.first().name)
        assertEquals(listOf("sub/guests.csv"), api.files(q = "guests").items.map { it.path })
    }

    @Test fun `renaming a file moves the path, a taken name is a conflict`() = runBlocking {
        val r = api.patchFile("sub/guests.csv", name = "list.csv")
        assertEquals("sub/list.csv", r.path); assertEquals("list.csv", r.name)
        try { api.patchFile("photo.jpg", name = "invite.png"); fail("no error") } catch (e: LibraryException) { assertEquals(409, e.status); assertEquals("A file with that name is already there", e.message) }
        try { api.patchFile("photo.jpg", name = "a/b"); fail("no error") } catch (e: LibraryException) { assertEquals(400, e.status) }
        assertTrue(api.patchFile("photo.jpg", pinned = true).pinned)
    }

    @Test fun `a deleted file is gone, thumbnails follow the contract`() = runBlocking {
        val t = api.thumb("invite.png", 160)!!
        assertFalse(t.original); assertEquals(png.size, t.bytes.size)
        val small = api.thumb("photo.jpg", 160)!!
        assertTrue(small.original)
        assertNull(api.thumb("big.jpg", 160))          // 415: the type tile
        assertNull(api.thumb("sub/guests.csv", 160))   // not a picture
        api.deleteFile("invite.png")
        assertNull(api.thumb("invite.png", 160))
        try { api.fileBytes("invite.png"); fail("no error") } catch (e: LibraryException) { assertTrue(e.gone) }
        assertEquals("a,b\n1,2\n", String(api.fileBytes("sub/guests.csv")))
    }

    @Test fun `a wrong token is a plain line`() = runBlocking {
        val bad = LibraryApi(OkHttpClient(), server = { ServerConfig(host.address, "nope") })
        try { bad.artifacts(); fail("no error") } catch (e: LibraryException) { assertEquals(401, e.status); assertEquals("The token was refused", e.message) }
    }

    // ---- the lists ----

    @Test fun `the list loads every page and keeps a copy on disk`() = runBlocking {
        val dir = tmp.newFolder("lib")
        val r = repo(dir = dir)
        r.artifacts.refresh()
        assertEquals(5, r.artifacts.state.value.items.size); assertTrue(r.artifacts.state.value.loaded); assertFalse(r.artifacts.state.value.offline)
        // A new run of the app shows the saved list before the network answers.
        val again = repo(dir = dir)
        host.stop()
        again.artifacts.refresh()
        assertEquals(5, again.artifacts.state.value.items.size); assertTrue(again.artifacts.state.value.offline)
    }

    @Test fun `offline the cached list stays, search and sort work on it, nothing is lost`() = runBlocking {
        val r = repo()
        r.files.refresh()
        host.stop()
        r.files.refresh()
        assertTrue(r.files.state.value.offline); assertEquals(5, r.files.state.value.items.size)
        r.files.search("guests")
        assertEquals(listOf("sub/guests.csv"), r.files.state.value.items.map { it.path })
        r.files.search("")
        r.files.sort(LibSort.Name)
        assertEquals("big.jpg", r.files.state.value.items.first().name)
        r.files.sort(LibSort.Size)
        assertEquals("big.jpg", r.files.state.value.items.first().name); assertEquals(5, r.files.state.value.items.size)
    }

    @Test fun `search asks the server and matches the automation name`() = runBlocking {
        val r = repo()
        r.artifacts.refresh(); r.artifacts.search("sunday")
        assertEquals(listOf("Weekly power report"), r.artifacts.state.value.items.map { it.title })
        r.artifacts.search("zebra")
        assertTrue(r.artifacts.state.value.items.isEmpty()); assertTrue(r.artifacts.state.value.loaded)
        r.artifacts.search("")
        assertEquals(5, r.artifacts.state.value.items.size)
    }

    @Test fun `delete hides the row, waits for Undo, then deletes`() = runBlocking {
        val r = repo(undoMs = 400)
        r.artifacts.refresh()
        val a = r.artifacts.state.value.items.first { it.title == "Cabin cost splitter" }
        r.artifacts.delete(a)
        assertEquals("Cabin cost splitter", r.artifacts.state.value.pendingTitle)
        assertFalse(r.artifacts.state.value.items.any { it.id == a.id })
        assertTrue("nothing was sent yet", lib.requests.none { it.startsWith("DELETE") })
        eventually(what = "the delete") { lib.requests.any { it.startsWith("DELETE /api/artifacts/${a.id}") } }
        eventually(what = "the line goes") { r.artifacts.state.value.pendingTitle == null }
        assertTrue(lib.artifacts.first { it.id == a.id }.deleted)
    }

    @Test fun `Undo puts the row back and never calls the server`() = runBlocking {
        val r = repo(undoMs = 300)
        r.files.refresh()
        val f = r.files.state.value.items.first { it.name == "photo.jpg" }
        r.files.delete(f)
        assertFalse(r.files.state.value.items.any { it.path == f.path })
        r.files.undo()
        assertTrue(r.files.state.value.items.any { it.path == f.path }); assertNull(r.files.state.value.pendingTitle)
        delay(600)
        assertTrue(lib.requests.none { it.startsWith("DELETE") }); assertEquals(5, lib.files.size)
    }

    @Test fun `a delete the server refuses comes back with a plain line`() = runBlocking {
        val r = repo(undoMs = 100)
        r.files.refresh()
        val f = r.files.state.value.items.first { it.name == "invite.png" }
        lib.files.removeAll { it.path == "invite.png" }           // gone behind our back: 404
        r.files.delete(f)
        eventually(what = "problem") { r.files.problem.value != null }
        assertEquals("Not found", r.files.problem.value)
        assertFalse(r.files.state.value.items.any { it.path == "invite.png" })
    }

    @Test fun `pin and rename go to the server and the list follows`() = runBlocking {
        val r = repo()
        r.artifacts.refresh()
        val a = r.artifacts.state.value.items.first { it.title == "Seed starting calendar" }
        r.artifacts.pin(a, true)
        assertEquals("Seed starting calendar", r.artifacts.state.value.items.first { it.pinned && it.id == a.id }.title)
        r.artifacts.rename(a, "Seeds")
        assertTrue(r.artifacts.state.value.items.any { it.title == "Seeds" })
        val f = repo().also { it.files.refresh() }
        f.files.rename(f.files.state.value.items.first { it.name == "photo.jpg" }, "invite.png")
        assertEquals("A file with that name is already there", f.files.problem.value)
    }

    @Test fun `a library change pushed on the socket refreshes the open list`() = runBlocking {
        val client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        val r = repo()
        r.listen(client.frames, client.connected)
        host.acceptNext(2)
        client.connect(ServerConfig(host.address, host.token))
        eventually(what = "connected") { host.connections.get() > 0 }
        r.artifacts.refresh()
        assertEquals(5, r.artifacts.state.value.items.size)
        lib.artifacts.add(FakeLibrary.Art("a_aaaaaaaaaaaaaaaa", "New thing", "2026-12-19T10:00:00.000Z"))
        host.libraryChanged("artifact", "added", "a_aaaaaaaaaaaaaaaa")
        eventually(what = "the new row") { r.artifacts.state.value.items.any { it.title == "New thing" } }
        // an unknown future change value still means refresh
        lib.artifacts.add(FakeLibrary.Art("a_bbbbbbbbbbbbbbbb", "Newer thing", "2026-12-19T11:00:00.000Z"))
        host.libraryChanged("artifact", "teleported", "a_bbbbbbbbbbbbbbbb")
        eventually(what = "the newer row") { r.artifacts.state.value.items.any { it.title == "Newer thing" } }
        client.disconnect()
    }

    @Test fun `the chat learns which of its artifacts were deleted`() = runBlocking {
        val r = repo()
        api.deleteArtifact(lib.artifacts[0].id)
        r.refreshGone("s1")
        assertEquals(setOf(lib.artifacts[0].id), r.gone.value)
    }

    // ---- notifications ----

    @Test fun `the server's test-conversation rule`() {
        listOf("e2e-16", "Test-foo", "e2e", "  test-x", "TEST", "E2E-1").forEach { assertTrue(it, NotifyLogic.isTest(it)) }
        listOf("testing", "my test-1", "e2e16", "", null, "Hearth").forEach { assertFalse(it.toString(), NotifyLogic.isTest(it)) }
    }

    @Test fun `only the main conversation and automations may notify, never a test conversation`() {
        val main = SessionInfo("s1", "Hearth"); val other = SessionInfo("s2", "Notes"); val test = SessionInfo("s3", "e2e-17"); val flagged = SessionInfo("s4", "x", hidden = true)
        assertTrue(NotifyLogic.mayNotify("s1", "s1", main, false))
        assertFalse(NotifyLogic.mayNotify("s2", "s1", other, false))
        assertTrue(NotifyLogic.mayNotify("s2", "s1", other, true))
        assertFalse(NotifyLogic.mayNotify("s3", "s1", test, true))
        assertFalse(NotifyLogic.mayNotify("s4", "s1", flagged, true))
        assertFalse(NotifyLogic.mayNotify("s9", "s1", null, true))      // the server does not list it: hidden
        assertFalse(NotifyLogic.mayNotify("s1", "s1", SessionInfo("s1", "test-main"), false))
    }

    // ---- the app ----

    @Test fun `the four tabs are Chat, Artifacts, Brain, Settings`() {
        assertEquals(listOf("Chat", "Artifacts", "Brain", "Settings"), HearthTab.entries.map { it.label })
        assertEquals(listOf("chat", "artifacts", "brain", "settings"), dev.dickey.hearth.ui.theme.TabRoutes)
    }

    @Test fun `dates, sizes, tiles and the cached ordering`() {
        val now = java.time.LocalDate.of(2026, 12, 18); val utc = java.time.ZoneOffset.UTC
        assertEquals("Today", LibraryLogic.day("2026-12-18T01:00:00Z", now, utc)); assertEquals("Yesterday", LibraryLogic.day("2026-12-17T23:00:00Z", now, utc))
        assertEquals("Dec 13", LibraryLogic.day("2026-12-13T10:00:00Z", now, utc)); assertEquals("Nov 28, 2025", LibraryLogic.day("2025-11-28T10:00:00Z", now, utc))
        assertEquals("212 KB", LibraryLogic.size(212_000)); assertEquals("4 KB", LibraryLogic.size(4096)); assertEquals("18 MB", LibraryLogic.size(18_000_000)); assertEquals("1.4 MB", LibraryLogic.size(1_400_000)); assertEquals("900 B", LibraryLogic.size(900))
        assertEquals("PDF", LibraryLogic.tile("pdf")); assertEquals("FILE", LibraryLogic.tile(""))
        val l = listOf(FileItem("b", "b", modified = "2", size = 1), FileItem("a", "A", modified = "1", size = 9), FileItem("c", "c", modified = "3", size = 5, pinned = true))
        fun order(s: LibSort) = LibraryLogic.arrange(l, s, { it.pinned }, { it.name }, { it.modified }, { it.size }).map { it.path }
        assertEquals(listOf("c", "b", "a"), order(LibSort.Newest)); assertEquals(listOf("c", "a", "b"), order(LibSort.Name)); assertEquals(listOf("c", "a", "b"), order(LibSort.Size))
    }

    @Test fun `files open as picture, pdf, text, or hand over`() {
        fun k(name: String, mime: String) = ViewerLogic.kind(FileItem(name, name, name.substringAfterLast('.', ""), mime))
        assertEquals(FileKind.Picture, k("a.png", "image/png")); assertEquals(FileKind.Pdf, k("a.pdf", "application/pdf")); assertEquals(FileKind.Text, k("a.csv", "text/csv"))
        assertEquals(FileKind.Text, k("a.json", "application/json")); assertEquals(FileKind.Other, k("a.zip", "application/zip")); assertEquals(FileKind.Other, k("a.svg", "image/svg+xml")); assertEquals(FileKind.Other, k("a.wav", "audio/wav"))
    }
}

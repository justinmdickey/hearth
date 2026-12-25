package dev.dickey.hearth.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import dev.dickey.hearth.eventually
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** A fake GitHub: `releases/latest`, `latest.json`, the APK and its .sha256, all on one local server. */
private class FakeGitHub : AutoCloseable {
    val server = MockWebServer()
    var apk = ByteArray(5000) { (it % 251).toByte() }
    var tag = "v1.4.0"
    var versionCode: Int? = 5
    var draft = false
    var prerelease = false
    var withSha = true
    var shaOverride: String? = null
    var releaseCode = 200
    var apkName = "hearth-1.4.0.apk"
    val hits = mutableListOf<String>()

    fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun start(): FakeGitHub {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                hits += path
                val base = server.url("/").toString().trimEnd('/')
                return when (path) {
                    "/repos/o/r/releases/latest" ->
                        if (releaseCode != 200) MockResponse.Builder().code(releaseCode).body("{}").build()
                        else MockResponse.Builder().body(release(base)).build()
                    "/dl/latest.json" -> MockResponse.Builder().body("""{"versionName":"${tag.removePrefix("v")}","versionCode":$versionCode}""").build()
                    "/dl/$apkName" -> MockResponse.Builder().body(okio.Buffer().write(apk)).build()
                    "/dl/$apkName.sha256" -> MockResponse.Builder().body("${shaOverride ?: sha(apk)}  $apkName\n").build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        return this
    }

    private fun release(base: String): String {
        val assets = buildList {
            add("""{"name":"$apkName","size":${apk.size},"browser_download_url":"$base/dl/$apkName"}""")
            if (withSha) add("""{"name":"$apkName.sha256","size":90,"browser_download_url":"$base/dl/$apkName.sha256"}""")
            if (versionCode != null) add("""{"name":"latest.json","size":40,"browser_download_url":"$base/dl/latest.json"}""")
        }.joinToString(",")
        return """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"body":"What is new\n\n---\nsha256: x","assets":[$assets]}"""
    }

    fun source(client: OkHttpClient = OkHttpClient()) = GitHubUpdateSource(client, "o/r", server.url("/").toString(), requireHttps = false)
    override fun close() = server.close()
}

private class FakeInstaller(var allowed: Boolean = true) : ApkInstaller {
    var installed: File? = null
    var failWith: UpdateException? = null
    var permissionOpened = false
    override fun canInstall() = allowed
    override fun openInstallPermissionSettings() { permissionOpened = true }
    override fun install(apk: File) { failWith?.let { throw it }; installed = apk }
}

class UpdateTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var gh: FakeGitHub
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before fun up() { gh = FakeGitHub().start() }
    @After fun down() { gh.close(); scope.cancel() }

    private fun manager(installer: ApkInstaller = FakeInstaller(), source: UpdateSource = gh.source(), name: String = "1.3.0", code: Int = 4, enabled: Boolean = true) =
        UpdateManager(source, installer, name, code, tmp.root, scope, enabled)

    // --- parsing ---

    @Test fun `versions compare by number not text`() {
        assertTrue(Versions.isNewer("1.10.0", "1.9.9"))
        assertTrue(Versions.isNewer("v2.0", "1.9.9"))
        assertFalse(Versions.isNewer("1.3.0", "1.3.0"))
        assertFalse(Versions.isNewer("1.3.0-rc1", "1.3.0"))
        assertFalse(Versions.isNewer("junk", "1.3.0"))
    }

    @Test fun `version code in the release wins over the name`() {
        val base = ReleaseInfo("v1.3.0", "1.3.0", null, "hearth-1.3.0.apk", "u", 1, "s", null, "")
        assertTrue(Versions.isUpdate(base.copy(version = "1.3.0", versionCode = 5), "1.9.0", 4))
        assertFalse(Versions.isUpdate(base.copy(version = "9.0.0", versionCode = 4), "1.3.0", 4))
        assertTrue(Versions.isUpdate(base.copy(version = "1.4.0"), "1.3.0", 4))
        assertFalse(Versions.isUpdate(base.copy(version = "1.3.0"), "1.3.0", 4))
    }

    @Test fun `checksum file in both formats`() {
        val h = "a".repeat(64)
        assertEquals(h, Checksum.parse("$h  hearth-1.4.0.apk\n", "hearth-1.4.0.apk"))
        assertEquals(h, Checksum.parse(h, "hearth-1.4.0.apk"))
        assertEquals(h, Checksum.parse("${h.uppercase()} *hearth-1.4.0.apk", "hearth-1.4.0.apk"))
        assertNull(Checksum.parse("$h  other.apk", "hearth-1.4.0.apk"))
        assertNull(Checksum.parse("nonsense", "hearth-1.4.0.apk"))
    }

    @Test fun `parser skips drafts, prereleases and releases without an apk`() {
        val ok = """{"tag_name":"v1.4.0","assets":[{"name":"hearth-1.4.0.apk","size":3,"browser_download_url":"https://github.com/a"}]}"""
        assertEquals("1.4.0", ReleaseParser.parse(ok)?.version)
        assertNull(ReleaseParser.parse(ok.replace("\"tag_name\"", "\"draft\":true,\"tag_name\"")))
        assertNull(ReleaseParser.parse(ok.replace("\"tag_name\"", "\"prerelease\":true,\"tag_name\"")))
        assertNull(ReleaseParser.parse("""{"tag_name":"v1.4.0","assets":[{"name":"notes.txt","browser_download_url":"x"}]}"""))
        assertNull(ReleaseParser.parse("not json"))
    }

    // --- the source against the fake GitHub ---

    @Test fun `latest reads the release and its version code`() = runBlocking {
        val info = gh.source().latest()
        assertEquals("1.4.0", info.version)
        assertEquals(5, info.versionCode)
        assertEquals("hearth-1.4.0.apk", info.apkName)
        assertTrue(info.sha256Url!!.endsWith(".sha256"))
    }

    @Test fun `a release without latest json still works by version name`() = runBlocking {
        gh.versionCode = null
        assertNull(gh.source().latest().versionCode)
    }

    @Test fun `download verifies the checksum and returns the file`() = runBlocking {
        val src = gh.source()
        val f = src.download(src.latest(), tmp.newFolder("d"), { _, _ -> })
        assertTrue(f.readBytes().contentEquals(gh.apk))
        assertEquals(emptyList<File>(), f.parentFile!!.listFiles()!!.filter { it.name.endsWith(".part") })
    }

    @Test fun `a wrong checksum deletes the download`() {
        gh.shaOverride = "0".repeat(64)
        val src = gh.source(); val dir = tmp.newFolder("d")
        val e = runCatching { runBlocking { src.download(src.latest(), dir) { _, _ -> } } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.ChecksumMismatch, e.kind)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun `a wrong size is refused`() {
        val src = gh.source(); val dir = tmp.newFolder("d")
        val info = runBlocking { src.latest() }.copy(apkSize = 10)
        val e = runCatching { runBlocking { src.download(info, dir) { _, _ -> } } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.SizeMismatch, e.kind)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun `no sha256 asset means no install`() {
        gh.withSha = false
        val src = gh.source()
        val e = runCatching { runBlocking { src.download(src.latest(), tmp.newFolder("d")) { _, _ -> } } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.NoChecksum, e.kind)
        assertFalse(gh.hits.any { it.endsWith(".apk") })
    }

    @Test fun `an asset on another host is refused`() {
        val src = gh.source()
        val info = runBlocking { src.latest() }.copy(apkUrl = "http://evil.example/hearth-1.4.0.apk")
        val e = runCatching { runBlocking { src.download(info, tmp.newFolder("d")) { _, _ -> } } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.UntrustedHost, e.kind)
    }

    @Test fun `404 and rate limit have their own words`() {
        gh.releaseCode = 404
        var e = runCatching { runBlocking { gh.source().latest() } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.BadRelease, e.kind)
        gh.releaseCode = 403
        e = runCatching { runBlocking { gh.source().latest() } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.RateLimit, e.kind)
    }

    @Test fun `offline gives the network permission hint`() {
        val src = gh.source()
        gh.close()
        val e = runCatching { runBlocking { src.latest() } }.exceptionOrNull() as UpdateException
        assertEquals(UpdateException.Kind.Offline, e.kind)
        assertTrue(e.message!!.contains("Network"))
        gh = FakeGitHub().start() // so @After can close
    }

    // --- the state machine ---

    @Test fun `newer code makes an update available`() = runBlocking {
        val m = manager(); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        assertEquals("1.4.0", (m.state.value as UpdateState.Available).info.version)
    }

    @Test fun `same code is up to date even with a newer looking name`() = runBlocking {
        gh.versionCode = 4
        val m = manager(); m.checkNow()
        eventually { m.state.value is UpdateState.UpToDate }
    }

    @Test fun `offline check fails with the hint and can be retried`() = runBlocking {
        gh.close()
        val m = manager(source = GitHubUpdateSource(OkHttpClient(), "o/r", "http://127.0.0.1:1/", requireHttps = false)); m.checkNow()
        eventually { m.state.value is UpdateState.Failed }
        assertEquals(GitHubUpdateSource.OFFLINE, (m.state.value as UpdateState.Failed).message)
        gh = FakeGitHub().start()
    }

    @Test fun `install downloads, verifies and hands the file to the installer`() = runBlocking {
        val inst = FakeInstaller(); val m = manager(inst); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        m.install()
        eventually { m.state.value is UpdateState.Installing && inst.installed != null }
        assertTrue(inst.installed!!.readBytes().contentEquals(gh.apk))
        assertEquals("hearth-1.4.0.apk", inst.installed!!.name)
        assertEquals("downloaded once", 1, gh.hits.count { it == "/dl/hearth-1.4.0.apk" })
    }

    @Test fun `without the unknown apps switch it asks and then goes on`() = runBlocking {
        val inst = FakeInstaller(allowed = false); val m = manager(inst); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        m.install()
        eventually { m.state.value is UpdateState.NeedsInstallPermission }
        m.openInstallPermissionSettings(); assertTrue(inst.permissionOpened)
        inst.allowed = true; m.retryAfterPermission()
        eventually { m.state.value is UpdateState.Installing }
    }

    @Test fun `a bad checksum ends in Failed and nothing is installed`() = runBlocking {
        gh.shaOverride = "f".repeat(64)
        val inst = FakeInstaller(); val m = manager(inst); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        m.install()
        eventually { m.state.value is UpdateState.Failed }
        assertNull(inst.installed)
    }

    @Test fun `confirmation opens now in front and later in the background`() = runBlocking {
        val inst = FakeInstaller(); val m = manager(inst); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        m.install(); eventually { m.state.value is UpdateState.Installing }
        var opened = 0
        m.onAppBackground(); m.onConfirmationNeeded { opened++ }
        assertEquals(0, opened); assertTrue(m.state.value is UpdateState.AwaitingConfirmation)
        m.onAppForeground(); assertEquals(1, opened)
    }

    @Test fun `installer failure shows the message and Try again keeps the release`() = runBlocking {
        val inst = FakeInstaller(); val m = manager(inst); m.checkNow()
        eventually { m.state.value is UpdateState.Available }
        m.install(); eventually { m.state.value is UpdateState.Installing }
        m.onInstallStatus(false, "Install canceled.")
        val f = m.state.value as UpdateState.Failed
        assertEquals("Install canceled.", f.message); assertEquals("v1.4.0", f.info!!.tag)
    }

    @Test fun `debug builds never check`() {
        val m = manager(enabled = false); m.checkNow()
        assertEquals(UpdateState.Disabled, m.state.value)
        assertTrue(gh.hits.isEmpty())
    }
}

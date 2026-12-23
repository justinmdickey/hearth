package dev.dickey.hearth.feature

import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.settings.UpdateLogic
import dev.dickey.hearth.update.ApkInstaller
import dev.dickey.hearth.update.ReleaseInfo
import dev.dickey.hearth.update.UpdateException
import dev.dickey.hearth.update.UpdateManager
import dev.dickey.hearth.update.UpdateSource
import dev.dickey.hearth.update.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The update lives at the bottom of Settings: when it checks by itself, what it says, and that one tap carries through to the installer. Fakes only. */
class SettingsUpdateTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun stop() { scope.cancel() }

    private val rel = ReleaseInfo("v9.9.0", "9.9.0", 999, "hearth-9.9.0.apk", "u", 8_400_000, "s", null, "Faster chat start.\nFixes a crash when the phone rotates.\n\n---\nsha256: abc")
    private val hour = 3_600_000L

    // ---- when Settings opens ----

    @Test fun `opening Settings checks when nothing was checked yet`() {
        assertTrue(UpdateLogic.checkOnOpen(UpdateState.Idle, 0))
    }

    @Test fun `a fresh answer is not asked for again, an old one is`() {
        val now = 100 * hour
        assertFalse(UpdateLogic.checkOnOpen(UpdateState.UpToDate(now - 5 * 60_000), now))
        assertFalse(UpdateLogic.checkOnOpen(UpdateState.UpToDate(now - 6 * hour + 1), now))
        assertTrue(UpdateLogic.checkOnOpen(UpdateState.UpToDate(now - 6 * hour), now))
    }

    @Test fun `nothing in progress, on offer or failed is disturbed by opening Settings`() {
        for (s in listOf(UpdateState.Disabled, UpdateState.Checking, UpdateState.Available(rel), UpdateState.Downloading(rel, 1, 2), UpdateState.NeedsInstallPermission(rel),
            UpdateState.Installing(rel), UpdateState.AwaitingConfirmation(rel), UpdateState.Failed("offline"), UpdateState.Failed("bad file", rel)))
            assertFalse(s.toString(), UpdateLogic.checkOnOpen(s, Long.MAX_VALUE / 2))
    }

    // ---- what it says ----

    @Test fun `release notes are short and stop at the checksum rule`() {
        assertEquals("Faster chat start.\nFixes a crash when the phone rotates.", UpdateLogic.shortNotes(rel.notes))
        assertEquals("", UpdateLogic.shortNotes("\n---\nsha256: abc"))
        val long = (1..20).joinToString("\n") { "Change number $it" }
        val cut = UpdateLogic.shortNotes(long)
        assertEquals(6, cut.lines().size); assertTrue(cut.endsWith("Change number 6…"))
        val wide = UpdateLogic.shortNotes("x".repeat(2000))
        assertEquals(401, wide.length); assertTrue(wide.endsWith("…"))
    }

    @Test fun `the download line carries the percent when the size is known`() {
        assertEquals("Downloading 9.9.0 · 36%", UpdateLogic.downloadLine(UpdateState.Downloading(rel, 3_100_000, 8_400_000)))
        assertEquals("Downloading 9.9.0", UpdateLogic.downloadLine(UpdateState.Downloading(rel, 3_100_000, 0)))
        assertNull(UpdateLogic.fraction(UpdateState.Downloading(rel, 5, 0)))
        assertEquals(1f, UpdateLogic.fraction(UpdateState.Downloading(rel, 50, 10))!!, 0f)
    }

    // ---- one tap carries through ----

    private class FakeSource(val rel: ReleaseInfo) : UpdateSource {
        var checks = 0; var downloads = 0; var failCheck: UpdateException? = null
        val progress = mutableListOf<Pair<Long, Long>>()
        override suspend fun latest(): ReleaseInfo { checks++; failCheck?.let { throw it }; return rel }
        override suspend fun download(info: ReleaseInfo, dir: File, progress: (done: Long, total: Long) -> Unit): File {
            downloads++
            dir.mkdirs()
            progress(info.apkSize / 2, info.apkSize); this.progress += info.apkSize / 2 to info.apkSize
            return File(dir, info.apkName).apply { writeText("apk") }
        }
    }
    private class FakeInstaller(var allowed: Boolean = true) : ApkInstaller {
        @Volatile var installed: File? = null; var opened = 0
        override fun canInstall() = allowed
        override fun openInstallPermissionSettings() { opened++ }
        override fun install(apk: File) { installed = apk }
    }
    private fun manager(src: FakeSource, inst: FakeInstaller) = UpdateManager(src, inst, "1.0.0", 1, tmp.newFolder(), scope)

    @Test fun `Update - one tap downloads and hands the file to the installer`() = runBlocking {
        val src = FakeSource(rel); val inst = FakeInstaller(); val m = manager(src, inst)
        m.checkNow()
        eventually(what = "on offer") { m.state.value is UpdateState.Available }
        m.install()
        eventually(what = "handed over") { m.state.value is UpdateState.Installing && inst.installed != null }
        assertEquals(1, src.downloads)
        assertEquals("hearth-9.9.0.apk", inst.installed?.name)
    }

    @Test fun `install permission missing - back from Android's page with it allowed, the install goes on by itself and nothing is downloaded twice`() = runBlocking {
        val src = FakeSource(rel); val inst = FakeInstaller(allowed = false); val m = manager(src, inst)
        m.onAppForeground()
        m.checkNow()
        eventually(what = "on offer") { m.state.value is UpdateState.Available }
        m.install()
        eventually(what = "asks for the permission") { m.state.value is UpdateState.NeedsInstallPermission }
        assertNull(inst.installed)
        m.openInstallPermissionSettings(); assertEquals(1, inst.opened)
        // The person is on Android's page.
        m.onAppBackground()
        // Back without allowing it: still asking, nothing installed.
        m.onAppForeground()
        assertTrue(m.state.value is UpdateState.NeedsInstallPermission); assertNull(inst.installed)
        m.onAppBackground()
        inst.allowed = true
        m.onAppForeground()
        eventually(what = "handed over") { m.state.value is UpdateState.Installing && inst.installed != null }
        assertEquals("hearth-9.9.0.apk", inst.installed?.name)
        assertEquals("the checked file is reused", 1, src.downloads)
    }

    @Test fun `coming to the front does not start an install nobody asked for`() = runBlocking {
        val src = FakeSource(rel); val inst = FakeInstaller(); val m = manager(src, inst)
        m.onAppForeground()
        assertEquals(UpdateState.Idle, m.state.value)
        m.checkNow()
        eventually(what = "on offer") { m.state.value is UpdateState.Available }
        m.onAppBackground(); m.onAppForeground()
        assertTrue(m.state.value is UpdateState.Available)
        assertEquals(0, src.downloads); assertNull(inst.installed)
    }

    @Test fun `a failed check says why and Try again checks again`() = runBlocking {
        val src = FakeSource(rel); val m = manager(src, FakeInstaller())
        src.failCheck = UpdateException(UpdateException.Kind.Offline, "Can't reach GitHub.")
        m.checkNow()
        eventually(what = "failed") { m.state.value is UpdateState.Failed }
        assertEquals(UpdateState.Failed("Can't reach GitHub."), m.state.value)
        assertFalse("opening Settings again does not hammer it", UpdateLogic.checkOnOpen(m.state.value, System.currentTimeMillis()))
        src.failCheck = null
        m.checkNow()
        eventually(what = "on offer") { m.state.value is UpdateState.Available }
        assertEquals(2, src.checks)
    }
}

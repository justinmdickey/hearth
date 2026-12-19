package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ProfileNotifications
import dev.dickey.hearth.model.Quiet
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.notify.RunWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalTime

/** 1.9.1: a profile's quiet hours hold back finished and automation notices; an approval still comes through. */
class Release191Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val alerts = Recorder()
    private var settingsOf: ProfileNotifications? = null
    private var now = LocalTime.of(23, 0)
    private lateinit var client: PiHostClient

    @Before fun setUp() {
        host.start()
        host.session("s1", "Bins")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        runBlocking { settings.setCurrentSession("s1") }
        val sessions = SessionsRepository(client, settings, scope)
        RunWatcher(null, client, sessions, settings, TranscriptCache(tmp.newFolder("tc")), alerts, MutableStateFlow(false), scope, null, { settingsOf }, { now }).start()
        host.acceptNext(3)
        client.connect(ServerConfig(host.address, host.token))
        runBlocking { eventually(what = "connected") { host.connections.get() > 0 } }
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun status(st: String) = host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", "s1"); put("status", st); put("running", true) })

    @Test fun `quiet hours wrap past midnight and include the start but not the end`() {
        val q = Quiet("22:00", "07:00")
        assertTrue(q.contains(LocalTime.of(22, 0))); assertTrue(q.contains(LocalTime.of(2, 30))); assertFalse(q.contains(LocalTime.of(7, 0))); assertFalse(q.contains(LocalTime.of(12, 0)))
        assertTrue(Quiet("09:00", "17:00").contains(LocalTime.of(9, 0))); assertFalse(Quiet("09:00", "17:00").contains(LocalTime.of(17, 0)))
        assertFalse("equal or unreadable never silences", Quiet("08:00", "08:00").contains(LocalTime.NOON) || Quiet("x", "y").contains(LocalTime.NOON))
        assertTrue(ProfileNotifications(enabled = false).silentAt(LocalTime.NOON)); assertFalse(ProfileNotifications().silentAt(LocalTime.NOON))
    }

    @Test fun `a run that finishes inside quiet hours does not notify, outside it does`() = runBlocking {
        settingsOf = ProfileNotifications(true, Quiet("22:00", "07:00"))
        status("streaming"); delay(100); status("idle"); delay(600)
        assertTrue(alerts.done.isEmpty())
        now = LocalTime.of(12, 0)
        status("streaming"); delay(100); status("idle")
        eventually(what = "notified after quiet hours") { alerts.done.size == 1 }
    }

    @Test fun `an approval comes through during quiet hours, even when the profile is off`() = runBlocking {
        settingsOf = ProfileNotifications(false, Quiet("22:00", "07:00"))
        host.requestApproval("s1", "a1", "Hearth wants to: run a command", "")
        eventually(what = "approval") { alerts.approvals.size == 1 }
        assertEquals("a1|run a command", alerts.approvals.single())
    }
}

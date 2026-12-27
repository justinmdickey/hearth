package dev.dickey.hearth.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.model.HelloInfo
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.notify.NotifyLogic
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.voice.Endpointer
import dev.dickey.hearth.voice.VoiceLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.ZoneOffset

class DataTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `settings defaults and round trip`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val s = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("a.preferences_pb").also { it.delete() } }, PlainSecretBox())
        assertEquals(Appearanceish(ThemeChoice.Dark, AccentChoice.Gold), s.appearance.first().let { Appearanceish(it.theme, it.accent) })
        assertFalse(s.voice.first().enabled); assertTrue(s.notifyDone.first()); assertNull(s.server.first())
        s.setTheme(ThemeChoice.Light); s.setAccent(AccentChoice.Teal); s.setSttAddress("https://v.example/v1"); s.setSttKey("k"); s.setTtsAddress("https://t.example"); s.setTtsVoice("nova"); s.hide("x")
        assertEquals(ThemeChoice.Light, s.appearance.first().theme); assertEquals(AccentChoice.Teal, s.appearance.first().accent)
        assertTrue(s.voice.first().enabled); assertEquals("k", s.stt.first().apiKey); assertEquals("nova", s.tts.first().voice); assertEquals("tts-1", s.tts.first().model); assertEquals(setOf("x"), s.hidden.first())
        s.setSttAddress(""); assertFalse(s.voice.first().enabled); assertTrue(s.tts.first().enabled)
        assertNull(s.currentSession.first()); s.setCurrentSession("s9"); assertEquals("s9", s.currentSession.first())
        scope.cancel()
    }
    @Test fun `profile colors are kept per profile and can go back to the default`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val s = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("profile-colors.preferences_pb").also { it.delete() } }, PlainSecretBox())
        assertEquals(emptyMap<String, AccentChoice>(), s.profileAccents.first())
        s.setProfileAccent("work", AccentChoice.Purple); s.setProfileAccent("homelab", AccentChoice.Teal)
        assertEquals(mapOf("work" to AccentChoice.Purple, "homelab" to AccentChoice.Teal), s.profileAccents.first())
        s.setProfileAccent("work", AccentChoice.Red)
        assertEquals(AccentChoice.Red, s.profileAccents.first()["work"])
        s.setProfileAccent("work", null)
        assertEquals(mapOf("homelab" to AccentChoice.Teal), s.profileAccents.first())
        scope.cancel()
    }
    private data class Appearanceish(val t: ThemeChoice, val a: AccentChoice)

    @Test fun `unknown theme means dark and unknown accent means gold`() { assertEquals(ThemeChoice.Dark, ThemeChoice.from("???")); assertEquals(AccentChoice.Gold, AccentChoice.from(null)) }

    @Test fun `transcript cache round trips and survives garbage`() {
        val c = TranscriptCache(tmp.newFolder("c"))
        assertTrue(c.load("s1").isEmpty())
        val e = dev.dickey.hearth.net.parseObject("""{"type":"message","id":"e1"}""")!!
        c.save("s1", listOf(e)); assertEquals(listOf(e), c.load("s1")); c.delete("s1"); assertTrue(c.load("s1").isEmpty())
    }

    @Test fun `new sessions start in the assistant home, else the first workspace, durable when offered`() {
        assertEquals(mapOf("cwd" to "/a", "engine" to "durable", "thinkingLevel" to "high"), NewSessionPolicy.fields(HelloInfo(durableSessions = true, assistantDir = "/a", workspaces = listOf("/w"))))
        assertEquals(mapOf("cwd" to "/w", "thinkingLevel" to "high"), NewSessionPolicy.fields(HelloInfo(workspaces = listOf("/w"))))
        assertEquals(mapOf("thinkingLevel" to "high"), NewSessionPolicy.fields(null))
    }

    @Test fun `notification text`() {
        assertEquals("Bin day is Thursday.", NotifyLogic.firstLine("\n## Bin day is Thursday.\nMore"))
        assertEquals("", NotifyLogic.firstLine(null))
        assertEquals("Searching · x", NotifyLogic.runningText("Searching · x", 3)); assertEquals("Working · 3 min", NotifyLogic.runningText(null, 3)); assertEquals("Working", NotifyLogic.runningText(null, 0))
    }

    @Test fun `voice endpoint accepts a base or the full address`() {
        assertEquals("https://s.example/v1/audio/transcriptions", VoiceLogic.endpoint("s.example"))
        assertEquals("http://s:8000/v1/audio/transcriptions", VoiceLogic.endpoint("http://s:8000/v1/"))
        assertEquals("http://s/v1/audio/transcriptions", VoiceLogic.endpoint("http://s/v1/audio/transcriptions"))
        assertNull(VoiceLogic.endpoint(" "))
    }

    @Test fun `wav header and level`() {
        val pcm = ByteArray(3200)
        val wav = VoiceLogic.wav(pcm)
        assertEquals(44 + 3200, wav.size); assertEquals("RIFF", String(wav, 0, 4)); assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(0f, VoiceLogic.level(pcm, pcm.size), 0f)
        val loud = ByteArray(200) { if (it % 2 == 1) 0x40 else 0 }
        assertTrue(VoiceLogic.level(loud, loud.size) > 0.4f)
        assertEquals("1:05", VoiceLogic.timer(65_000))
    }

    @Test fun `a spoken turn ends after a pause that follows speech, never on silence alone`() {
        val e = Endpointer(0.02f, 1000, 60_000)
        assertFalse(e.feed(0.0f, 500, 0)); assertFalse(e.feed(0.0f, 5000, 0))
        assertFalse(e.feed(0.1f, 6000, 0)); assertFalse(e.feed(0.0f, 6100, 0)); assertFalse(e.feed(0.0f, 7000, 0))
        assertTrue(e.feed(0.0f, 7200, 0))
        assertTrue(Endpointer().feed(0f, 61_000, 0))
    }
}

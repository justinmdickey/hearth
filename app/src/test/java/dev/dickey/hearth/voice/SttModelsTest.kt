package dev.dickey.hearth.voice

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.SttModelsRepository
import dev.dickey.hearth.feature.chat.LateWords
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.VoiceApi
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

/** Which speech model a profile dictates with. Invented names. */
class SttModelsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val host = FakePiHost()
    private val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    private lateinit var settings: SettingsStore
    private lateinit var repo: SttModelsRepository
    private val house = SttChoice.Model("house", "House", "This server")

    @Before fun up() {
        host.start()
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        repo = SttModelsRepository(VoiceApi(OkHttpClient()) { ServerConfig(host.address, host.token) }, settings) { said += it }
    }
    @After fun down() { scope.cancel(); host.stop() }

    private fun list(vararg models: String, unreachable: String = "") = parseObject("""{"models":[${models.joinToString(",")}],"unreachable":[$unreachable]}""")!!
    private fun m(id: String, label: String, provider: String, live: Boolean) = """{"id":"$id","label":"$label","provider":"$provider","live":$live}"""

    @Test fun `the choice is each profile's own`() = runBlocking {
        repo.choose("work", house)
        assertEquals(house, repo.choice("work").first()); assertNull(repo.choice("personal").first()); assertNull(repo.choice(null).first())
        repo.choose(null, SttChoice.Own)
        assertEquals("no profile yet is Personal", SttChoice.Own, repo.choice("personal").first()); assertEquals(house, repo.choice("work").first())
    }

    @Test fun `a choice is stored and read back whole`() {
        for (c in listOf(SttChoice.Default, SttChoice.Own, house, SttChoice.Model("a:b/c", "A\nB"), SttChoice.Model("gw:a", "A", "Gateway", live = false))) {
            val back = SttChoice.unpack(SttChoice.pack(c))
            assertEquals(if (c is SttChoice.Model) c.copy(label = c.label.replace('\n', ' ')) else c, back)
        }
        assertEquals("one stored before 1.35 is live", house, SttChoice.unpack("model\nhouse\nHouse\nThis server"))
        assertNull(SttChoice.unpack(null)); assertNull(SttChoice.unpack("model\n")); assertNull(SttChoice.unpack("something newer"))
    }

    @Test fun `never chosen is as it was, a choice wins over the own address, an older server knows no choice`() {
        val e = { f: Boolean?, c: SttChoice?, own: Boolean -> SttModelLogic.effective(f, c, own) }
        assertEquals(SttChoice.Own, e(true, null, true)); assertEquals(SttChoice.Default, e(true, null, false))
        assertEquals(SttChoice.Default, e(true, SttChoice.Default, true)); assertEquals(house, e(true, house, true))
        assertEquals("the address was removed", SttChoice.Default, e(true, SttChoice.Own, false))
        assertEquals("the server has not said yet", house, e(null, house, true))
        assertEquals(SttChoice.Own, e(false, house, true)); assertEquals(SttChoice.Default, e(false, house, false)); assertEquals(SttChoice.Own, e(false, SttChoice.Default, true))
    }

    @Test fun `the mic works with an own address or a server that lists models`() {
        assertTrue(SttModelLogic.available(true, false)); assertTrue(SttModelLogic.available(false, true)); assertFalse(SttModelLogic.available(false, false))
    }

    @Test fun `the list is read for the profile, and unknown fields and broken entries do no harm`() = runBlocking {
        host.voiceModels = list(m("house", "House", "This server", true), """{"label":"no id"}""", """{"id":"x:y","new":1}""", unreachable = "\"Gateway\"")
        repo.load("work")
        assertEquals(listOf("work"), host.voiceAsked.toList())
        assertEquals(SttModelList(listOf(SttModel("house", "House", "This server", true), SttModel("x:y", "x:y", "Other", false)), listOf("Gateway")), repo.state.value.list)
        repo.load(null); assertEquals("personal", host.voiceAsked.last())
    }

    @Test fun `a chosen model that is gone goes back to the default and is said once`() = runBlocking {
        repo.choose("work", house)
        host.voiceModels = list(m("other", "Other", "This server", true))
        repo.load("work"); repo.load("work"); repo.letGo("work", house)
        assertEquals(SttChoice.Default, repo.choice("work").first())
        assertEquals(listOf("House is gone. Dictation uses Hearth\u2019s default."), said.toList())
    }

    @Test fun `gone is only what the server knows to be gone`() {
        val gw = SttChoice.Model("gw:a", "A", "Gateway")
        val other = SttModel("x", "X", "This server", true)
        assertFalse("its provider could not be asked", SttModelLogic.gone(gw, SttModelList(listOf(other), listOf("Gateway"))))
        assertTrue(SttModelLogic.gone(gw, SttModelList(listOf(other), listOf("Someone else"))))
        assertTrue("there, but nothing can use it any more", SttModelLogic.gone(gw, SttModelList(listOf(SttModel("gw:a", "A", "Gateway", false)))))
        assertFalse(SttModelLogic.gone(gw, SttModelList(listOf(SttModel("gw:a", "A", "Gateway", true)))))
        assertFalse("it takes recordings", SttModelLogic.gone(gw, SttModelList(listOf(SttModel("gw:a", "A", "Gateway", false, transcribes = true)))))
        assertFalse("behind Show all", SttModelLogic.gone(gw, SttModelList(unknown = listOf(SttModel("gw:a", "A", "Gateway", false, transcribes = true)))))
        assertFalse(SttModelLogic.gone(null, SttModelList())); assertFalse(SttModelLogic.gone(SttChoice.Own, SttModelList()))
    }

    @Test fun `a list that can't be read keeps the choice and says why`() = runBlocking {
        repo.choose("work", house)
        repo.load("work")          // 404: this server has no such call
        assertEquals(house, repo.choice("work").first()); assertTrue(said.isEmpty()); assertTrue(repo.state.value.problem != null); assertFalse(repo.state.value.loading)
    }

    @Test fun `the box says what is going on, and one word on an older server`() {
        val s = SttModelLogic::status
        assertEquals("Connecting, keep talking", s(DictPhase.Connecting, false, true)); assertEquals("Listening", s(DictPhase.Live, false, true))
        assertEquals("Listening, words come after you stop", s(DictPhase.AfterStop, false, true)); assertEquals("Transcribing", s(DictPhase.Live, true, true))
        assertEquals("it ended by itself", "Transcribing", s(DictPhase.Working, false, true))
        for (p in DictPhase.entries) for (stopping in listOf(true, false)) assertEquals("Listening", s(p, stopping, false))
    }

    @Test fun `every error has a sentence, the server's own first`() {
        assertEquals("House is asleep.", SttModelLogic.errorLine("model_unavailable", " House is asleep. "))
        for (c in listOf("model_unavailable", "model_dropped", "unknown_model", "model_not_live", "bad_request", null, "newer")) {
            val line = SttModelLogic.errorLine(c, null); assertTrue(line, line.length > 10 && "_" !in line)
        }
    }

    @Test fun `features without the keys are off`() {
        val old = ServerFeatures.of(parseObject("""{"projects":1}""")); assertFalse(old.voiceModels || old.projectToChats)
        val new = ServerFeatures.of(parseObject("""{"projects":1,"voiceModels":1,"projectToChats":1}""")); assertTrue(new.voiceModels && new.projectToChats)
    }

    // ---- words that come after the chat was left

    @Test fun `late words replace the first version, once, and follow what was changed meanwhile`() {
        assertEquals("Hi. Buy oat milk.", LateWords.settle("Hi. buy oat", "buy oat", "Buy oat milk."))
        assertEquals("Hi. Buy oat milk.", LateWords.settle("Hi. Buy oat milk.", "buy oat", "Buy oat milk."))
        assertEquals("the first part was sent", "milk", LateWords.settle("", "buy oat", "buy oat milk"))
        assertEquals("typed", LateWords.settle("typed", "", "")); assertEquals("typed words", LateWords.settle("typed", "", "words"))
    }

    @Test fun `late words go to the open box, or to disk and to the next box that opens`() {
        val disk = HashMap<String, String>(mapOf("c1" to "buy oat"))
        val late = LateWords { c, change -> disk[c] = change(disk[c].orEmpty()) }
        var box = "buy oat"
        val letGo = late.hold("c1") { had, now -> box = LateWords.settle(box, had, now) }
        late.deliver("c1", "buy oat", "buy oat milk"); assertEquals("buy oat milk", box); assertEquals("buy oat", disk["c1"])
        letGo()
        late.deliver("c1", "buy oat", "buy oat milk"); assertEquals("buy oat milk", disk["c1"])
        var next = "buy oat"          // read a moment before the words were written
        late.hold("c1") { had, now -> next = LateWords.settle(next, had, now) }; assertEquals("buy oat milk", next)
    }
}

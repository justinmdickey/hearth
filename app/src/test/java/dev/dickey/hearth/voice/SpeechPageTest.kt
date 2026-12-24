package dev.dickey.hearth.voice

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.VoiceException
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The Speech to text page's rules, a finished recording's way to its text, and what an address says it has. Invented names. */
class SpeechPageTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun m(id: String, label: String, provider: String, live: Boolean = false, t: Boolean = !live) = SttModel(id, label, provider, live, t)
    private val house = m("house", "House", "This server", live = true)
    private val list = SttModelList(
        listOf(house, m("one:a", "A", "One"), m("two:x/asr", "asr", "Two"), m("two:y/asr", "asr", "Two"), m("off:z", "Z", "Off", t = false)),
        unknown = listOf(m("two:chat", "chat", "Two"), m("box:some", "some", "Box")),
    )

    @Test fun `only services with something that can be used are offered`() {
        assertEquals(listOf("Hearth", "One", "Two"), SpeechPage.services(list, false).map { it.name })
        assertEquals("Custom", SpeechPage.services(list, true).last().name)
        assertEquals(listOf("Box"), SpeechPage.unmarkedServices(list).map { it.name })
        assertEquals(listOf("Hearth"), SpeechPage.services(null, false).map { it.name })
    }

    @Test fun `one model is taken, more are asked about, Hearth needs no asking`() {
        val p = { s: SpeechService, own: Boolean -> SpeechPage.picked(s, list, own) }
        assertEquals(SpeechPage.Next.Take(SttChoice.Model("one:a", "A", "One", live = false)), p(SpeechService.Provider("One"), false))
        assertEquals(SpeechPage.Next.AskModel, p(SpeechService.Provider("Two"), false))
        assertEquals(SpeechPage.Next.Take(SttChoice.Default), p(SpeechService.Hearth, true))
        assertEquals(SpeechPage.Next.Take(SttChoice.Own), p(SpeechService.Custom, true)); assertEquals(SpeechPage.Next.Form, p(SpeechService.Custom, false))
    }

    @Test fun `Live and equal names have a second line`() {
        val two = SpeechPage.options(SpeechPage.models(list, SpeechService.Provider("Two")))
        assertEquals(listOf("two:x/asr", "two:y/asr"), two.map { it.second })
        assertEquals("Live", SpeechPage.options(listOf(house)).single().second); assertNull(SpeechPage.options(listOf(m("one:a", "A", "One"))).single().second)
        assertEquals(listOf("two:y/asr"), SpeechPage.search(two, " Y/ ").map { it.second })
    }

    @Test fun `every choice belongs to a service`() {
        assertEquals(SpeechService.Hearth, SpeechPage.serviceOf(SttChoice.Default)); assertEquals(SpeechService.Custom, SpeechPage.serviceOf(SttChoice.Own))
        assertEquals(SpeechService.Hearth, SpeechPage.serviceOf(SttChoice.Model("house", "House", "This server"))); assertEquals(SpeechService.Provider("One"), SpeechPage.serviceOf(SttChoice.Model("one:a", "A", "One", false)))
    }

    @Test fun `a provider that was just added says what it lacks`() {
        assertNull(SpeechPage.addedLine("One", list))
        assertEquals("Box doesn\u2019t say which of its models are for speech.", SpeechPage.addedLine("Box", list))
        assertEquals("New has no speech models.", SpeechPage.addedLine("New", list))
        assertEquals("Can\u2019t reach New right now.", SpeechPage.addedLine("New", list.copy(unreachable = listOf("New"))))
    }

    @Test fun `a model that needs a recording is not used where recordings are not taken`() {
        val rec = SttChoice.Model("one:a", "A", "One", live = false)
        assertEquals(SttChoice.Default, SttModelLogic.effective(true, rec, false, recordings = false)); assertEquals(rec, SttModelLogic.effective(true, rec, false, null))
        assertEquals("used the other way now", rec.copy(live = true), SttModelLogic.moved(rec, SttModelList(listOf(m("one:a", "A", "One", live = true))))); assertNull(SttModelLogic.moved(rec, list))
    }

    // ---- recordings

    @Test fun `a recording is on disk from its first sound and gone with its text`() {
        val r = Recordings(tmp.root)
        val clip = r.start("chat/1@x"); val pcm = ByteArray(40_000) { it.toByte() }
        clip.write(pcm, pcm.size); clip.write(pcm, 100)
        assertTrue("being recorded is not waiting", r.waiting.value.isEmpty())
        // The app dies here; the next one finds it.
        val next = Recordings(tmp.root)
        assertEquals(mapOf("chat/1@x" to WaitingRecordings(1, null)), next.waiting.value)
        val found = next.take("chat/1@x").single(); assertTrue(next.waiting.value.isEmpty())
        assertArrayEquals(VoiceLogic.wav(pcm + pcm.copyOf(100)), found.wav())
        found.failed("No."); assertEquals(WaitingRecordings(1, "No."), next.waiting.value["chat/1@x"])
        next.take("chat/1@x").single().sent(); assertTrue(next.waiting.value.isEmpty()); assertEquals(0, tmp.root.list()!!.size)
    }

    @Test fun `half a second is not worth keeping, and each chat has its own`() {
        val r = Recordings(tmp.root)
        r.start("a").also { it.write(ByteArray(100), 100) }.failed("No."); assertTrue(r.waiting.value.isEmpty())
        for (c in listOf("a", "a", "b")) r.start(c).also { it.write(ByteArray(20_000), 20_000) }.failed("No.")
        assertEquals(2, r.waiting.value["a"]!!.count); r.drop("a"); assertEquals(setOf("b"), r.waiting.value.keys)
    }

    private fun Recordings.keep(chat: String) = start(chat).also { it.write(ByteArray(20_000), 20_000); it.failed("No.") }

    @Test fun `the new chat's recordings move to the chat it becomes, also one that is on its way`() {
        val r = Recordings(tmp.root); r.keep(""); r.keep("other"); val going = r.start(""); going.write(ByteArray(20_000), 20_000); val silent = r.start("")
        r.move("", "n/1")
        assertEquals(mapOf("n/1" to WaitingRecordings(1, "No."), "other" to WaitingRecordings(1, "No.")), r.waiting.value); assertEquals("n/1", going.chat)
        going.write(ByteArray(4), 4); assertEquals(20_004 + 44, going.wav().size); silent.write(ByteArray(20_000), 20_000)
        going.failed("Still no."); silent.failed("Still no."); assertEquals(WaitingRecordings(3, "Still no."), r.waiting.value["n/1"])
        assertEquals("after a restart, too", 3, Recordings(tmp.root).waiting.value["n/1"]!!.count)
        r.drop("n/1"); assertEquals(1, tmp.root.list()!!.size)
    }

    @Test fun `a chat that is gone leaves no sound behind, not even one on its way`() {
        val r = Recordings(tmp.root); r.keep("a"); r.keep("b"); val going = r.start("a"); going.write(ByteArray(20_000), 20_000); val silent = r.start("a"); assertEquals(setOf("a", "b"), r.chats())
        r.forget("a"); for (c in listOf(going, silent)) { c.write(ByteArray(20_000), 20_000); c.failed("No.") }
        assertEquals(setOf("b"), r.waiting.value.keys); assertEquals(1, tmp.root.list()!!.size)
    }

    @Test fun `only disconnecting clears them all, another address does not`() {
        val r = Recordings(tmp.root); r.keep("a"); r.keep("")
        val address = kotlinx.coroutines.flow.MutableStateFlow<String?>("https://one.example.com"); val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        try {
            RecordingKeeper(r, address, kotlinx.coroutines.flow.emptyFlow(), kotlinx.coroutines.flow.emptyFlow(), { null }, scope).start()
            address.value = "https://two.example.com"; Thread.sleep(200); assertEquals(setOf("a", ""), r.waiting.value.keys)
            address.value = null; runBlocking { kotlinx.coroutines.withTimeout(10_000) { r.waiting.first { it.isEmpty() } } }; assertEquals("nothing is left", 0, tmp.root.list()!!.size)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun `a deleted chat takes its recordings along, Undo keeps them, and what can't be asked is kept`() = runBlocking {
        val r = Recordings(tmp.root); listOf("", "deleted", "undone", "purged", "away", "unsure", "here").forEach { r.keep(it) }
        val there = java.util.concurrent.ConcurrentHashMap<String, Boolean>(mapOf("here" to true, "deleted" to true, "undone" to true, "purged" to true, "away" to false))
        val frames = kotlinx.coroutines.flow.MutableSharedFlow<dev.dickey.hearth.net.Frame>(extraBufferCapacity = 8); val connected = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 8)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        fun until(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 20_000; while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what, ${r.waiting.value.keys}"); Thread.sleep(10) } }
        fun hear(id: String, change: String) = frames.tryEmit(dev.dickey.hearth.net.Frame("chats.changed", null, null, parseObject("""{"type":"chats.changed","change":"$change","chatId":"$id"}""")!!))
        try {
            RecordingKeeper(r, kotlinx.coroutines.flow.flowOf("https://one.example.com"), frames, connected, { there[it] }, scope, undoMs = 400).start()
            connected.tryEmit(1); until("deleted while away") { "away" !in r.waiting.value }; assertEquals(6, r.waiting.value.size)
            hear("purged", "purged"); until("purged") { "purged" !in r.waiting.value }
            there["deleted"] = false; there["undone"] = false; hear("deleted", "deleted"); hear("undone", "deleted"); assertTrue("not before Undo is over", "deleted" in r.waiting.value)
            there["undone"] = true
            until("deleted") { "deleted" !in r.waiting.value }; Thread.sleep(200)
            assertEquals(setOf("", "undone", "unsure", "here"), r.waiting.value.keys)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    /** A phone whose storage takes [room] bytes. */
    private class Tight(val room: Int, val kept: MemoryClip = MemoryClip()) : Clip by kept {
        var let = false; var why: String? = null
        override fun write(pcm: ByteArray, len: Int) { if (kept.size + len > room) throw java.io.IOException("No space left on device"); kept.write(pcm, len) }
        override fun sent() { let = true }
        override fun failed(why: String) { this.why = why }
    }
    private class Talking : MicInput {
        @Volatile var broke: Throwable? = null
        override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = null
        override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) { try { while (true) { onPcm(ByteArray(3_200), 3_200); kotlinx.coroutines.delay(5) } } catch (e: Throwable) { if (e !is kotlinx.coroutines.CancellationException) broke = e; throw e } }
    }
    private fun dictated(clip: Tight, answer: (ByteArray) -> String): Pair<DictState, Talking> = runBlocking {
        val mic = Talking(); val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val d = Dictation(scope, mic, BatchSttConnector(scope, object : SpeechToText { override suspend fun transcribe(wav: ByteArray) = answer(wav) }) { clip })
        try { d.start(); kotlinx.coroutines.withTimeout(10_000) { while (!d.ui.value.state.done) kotlinx.coroutines.delay(10) }; d.stop() to mic } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    @Test fun `a full phone ends the dictation with a line, and what was recorded gets its text`() {
        var heard = 0; val clip = Tight(10_000)
        val (st, mic) = dictated(clip) { heard = it.size - 44; "All of it." }
        assertNull("nothing breaks on the microphone's thread", mic.broke); assertEquals(9_600, heard)
        assertEquals("All of it.", st.settled); assertEquals(BatchSttConnector.FULL, st.note); assertNull(st.error); assertTrue(clip.let)
    }

    @Test fun `on a full phone a recording that gets no text still waits, and none at all has only the reason`() {
        val clip = Tight(10_000); val (st, _) = dictated(clip) { throw IllegalStateException("Not now.") }
        assertEquals("Not now.", st.error); assertEquals("Not now.", clip.why); assertFalse(clip.let)
        val none = Tight(100); val (no, mic) = dictated(none) { throw AssertionError("there is nothing to send") }
        assertNull(mic.broke); assertEquals(BatchSttConnector.NO_ROOM, no.error); assertEquals("", no.settled); assertTrue(none.let)
    }

    @Test fun `half a sound at the end of a broken write is left out`() {
        java.io.File(tmp.root, "a@1.pcm").writeBytes(ByteArray(20_001))
        assertEquals(20_000 + 44, Recordings(tmp.root).take("a").single().wav().size)
    }

    @Test fun `after the longest recording it ends by itself, says so and keeps what was said`() = runBlocking {
        var heard = 0
        val link = BatchSttConnector(this, object : SpeechToText { override suspend fun transcribe(wav: ByteArray): String { heard = wav.size - 44; return "All of it." } }, maxBytes = 6_400).open()
        repeat(5) { link.audio(ByteArray(3_200), 3_200) }
        val st = link.events.toList().fold(DictState()) { s, e -> DictReducer.apply(s, e) }
        assertEquals("what came after the end is not part of it", 6_400, heard)
        assertEquals("All of it.", st.settled); assertEquals(BatchSttConnector.LIMIT, st.note); assertNull(st.error)
    }

    @Test fun `the server gets the whole id, and its own sentence is shown`() = runBlocking {
        val host = FakePiHost(); host.start()
        try {
            var again = 0
            val stt = ServerStt(OkHttpClient(), "work", "two:x/asr", { ServerConfig(host.address, host.token) }) { again++ }
            val clip = Recordings(tmp.root).start("c").also { it.write(ByteArray(20_000), 20_000) }
            assertEquals("Buy oat milk.", stt.transcribe(clip)); assertEquals(FakePiHost.SentRecording("work", "two:x/asr", 20_044), host.recordingsSent.single())
            host.transcribe = { Triple(409, "busy", "Two are being written down. Try again in a moment.") }
            assertEquals("Two are being written down. Try again in a moment.", runCatching { stt.transcribe(clip) }.exceptionOrNull()?.message); assertEquals(0, again)
            host.transcribe = { Triple(409, "unknown_model", "Gone.") }
            assertTrue(runCatching { stt.transcribe(clip) }.exceptionOrNull() is VoiceException); assertEquals("the list is read again", 1, again)
        } finally { host.stop() }
    }

    // ---- an address of one's own

    private fun entry(json: String) = parseObject(json)!!
    @Test fun `speech models are known by what they say, else by their name`() {
        val f = { id: String, more: String, k: SpeechKind -> EndpointModels.fits(entry("""{"id":"$id"$more}"""), id, k) }
        val txt = SpeechKind.ToText; val spk = SpeechKind.ToSpeech
        assertTrue(f("abc", ""","task":"automatic-speech-recognition"""", txt)); assertTrue(f("abc", ""","capabilities":{"transcription":true}""", txt)); assertFalse(f("abc", ""","capabilities":{"transcription":false}""", txt))
        assertTrue(f("Systran/faster-whisper-small", "", txt)); assertTrue(f("gpt-4o-mini-transcribe", "", txt)); assertFalse(f("some-chat-7b", "", txt)); assertFalse(f("broadcast", "", txt))
        assertTrue(f("kokoro", "", spk)); assertTrue(f("abc", ""","task":"text-to-speech"""", spk)); assertFalse(f("whisper-1", "", spk)); assertFalse(f("tts-1", "", txt)); assertFalse(f("whisper", ""","task":"text-to-speech"""", txt))
    }

    private class Speech(val models: String?, val voices: String? = null, val key: String? = null) : Dispatcher() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val p = request.url.encodedPath; asked += p + "|" + request.body?.utf8().orEmpty()
            if (key != null && request.headers["Authorization"] != "Bearer $key") return MockResponse.Builder().code(401).build()
            val body = when (p) { "/v1/models" -> models; "/v1/audio/voices" -> voices; "/v1/audio/transcriptions" -> """{"text":""}"""; "/v1/audio/speech" -> "mp3"; else -> null }
            return if (body == null) MockResponse.Builder().code(404).build() else MockResponse.Builder().body(body).build()
        }
    }
    private fun with(s: Speech, block: suspend (String) -> Unit) = MockWebServer().use { w -> w.dispatcher = s; w.start(); runBlocking { block(w.url("/v1").toString()) } }
    private suspend fun connect(base: String, model: String = "whisper-1", key: String = "", voice: String? = null) =
        EndpointCheck.connect(OkHttpClient(), EndpointDraft(base, key, model, voice), if (voice == null) SpeechKind.ToText else SpeechKind.ToSpeech)

    @Test fun `the one speech model is picked, more are asked about, a chosen one stays`() {
        with(Speech("""{"data":[{"id":"chat-7b"},{"id":"some-asr"}]}""")) { base ->
            assertEquals("some-asr", (connect(base) as Connected.Works).draft.model)
            assertEquals("the full address of the call works too", "some-asr", (connect("$base/audio/transcriptions") as Connected.Works).draft.model)
        }
        val two = Speech("""{"data":[{"id":"a-asr"},{"id":"b-asr"},{"id":"chat-7b"}]}""")
        with(two) { base ->
            assertEquals(Connected.Choose(FoundModels(listOf("a-asr", "b-asr"), listOf("chat-7b"))), connect(base)); assertTrue("nothing is tried before", two.asked.none { "transcriptions" in it })
            assertEquals("b-asr", (connect(base, "b-asr") as Connected.Works).draft.model)
        }
    }

    @Test fun `an address without a list takes the typed name, a refused key is said`() {
        with(Speech(null)) { base -> assertEquals(Connected.Works(EndpointDraft(base, "", "my-model"), null, null), connect(base, "my-model")) }
        with(Speech("""{"data":[{"id":"a-asr"}]}""", key = "right")) { base ->
            assertEquals("That key was refused.", (connect(base, key = "wrong") as Connected.Failed).line); assertTrue(connect(base, key = "right") is Connected.Works)
        }
        val f = runBlocking { connect("http://127.0.0.1:1") } as Connected.Failed
        assertEquals("Can't connect. Check the address.", f.line); assertFalse("no name helps", f.reached)
    }

    @Test fun `a saved key goes to its own address only`() {
        val saved = EndpointDraft("https://a.example.com/v1", "secret", "m")
        assertEquals("secret", EndpointCheck.key(" https://a.example.com/v1", "", saved)); assertEquals("", EndpointCheck.key("https://b.example.com/v1", "", saved)); assertEquals("new", EndpointCheck.key(saved.address, "new", saved))
    }

    @Test fun `voices come from the address, and one it has is used`() {
        with(Speech("""{"data":[{"id":"kokoro"}]}""", """{"voices":["ann",{"voice_id":"ben"}]}""")) { base ->
            val w = connect(base, "tts-1", voice = "alloy") as Connected.Works; assertEquals(EndpointDraft(base, "", "kokoro", "ann"), w.draft); assertEquals(listOf("ann", "ben"), w.voices)
            assertEquals("ben", (connect(base, "kokoro", voice = "ben") as Connected.Works).draft.voice)
        }
        with(Speech(null)) { base -> assertEquals("alloy", (connect(base, "", voice = "") as Connected.Works).draft.voice) }
    }
}

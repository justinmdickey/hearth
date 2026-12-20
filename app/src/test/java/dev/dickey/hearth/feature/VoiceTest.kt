package dev.dickey.hearth.feature

import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.chat.SlashCommand
import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.voice.EndpointCheck
import dev.dickey.hearth.voice.RemoteSpeech
import dev.dickey.hearth.voice.RemoteStt
import dev.dickey.hearth.voice.VoiceLogic
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceTest {
    @Test fun `slash commands parse only when exact, and suggest while typing`() {
        assertEquals(SlashCommand.New, SlashCommands.parse("/new")); assertEquals(SlashCommand.New, SlashCommands.parse(" /NEW "))
        assertEquals("1.13 drops the /clear alias", null, SlashCommands.parse("/clear"))
        assertEquals(SlashCommand.Compact, SlashCommands.parse("/compact"))
        assertEquals(null, SlashCommands.parse("/new thing")); assertEquals(null, SlashCommands.parse("hello /new"))
        assertEquals(listOf(SlashCommand.New, SlashCommand.Compact), SlashCommands.suggest("/"))
        assertEquals(listOf(SlashCommand.New), SlashCommands.suggest("/ne")); assertEquals(listOf(SlashCommand.Compact), SlashCommands.suggest("/co"))
        assertTrue(SlashCommands.suggest("hello").isEmpty()); assertTrue(SlashCommands.suggest("/new x").isEmpty()); assertTrue(SlashCommands.suggest("/zzz").isEmpty())
    }

    @Test fun `endpoint builder handles speech leaf too`() {
        assertEquals("https://t.example/v1/audio/speech", VoiceLogic.endpoint("t.example", "audio/speech"))
        assertEquals("http://t/v1/audio/speech", VoiceLogic.endpoint("http://t/v1/audio/speech", "audio/speech"))
    }

    @Test fun `speakable text drops code and markup`() {
        val md = "# Plan\n\nWater **on Thursday**, see [the guide](https://x.example).\n\n```\nrm -rf\n```\n- repot in spring"
        val say = VoiceLogic.speakable(md)
        assertTrue(say, "rm -rf" !in say && "**" !in say && "https" !in say && "#" !in say)
        assertTrue(say, "Water on Thursday" in say && "the guide" in say && "repot in spring" in say)
    }

    @Test fun `chunks keep sentences whole and respect the limit`() {
        val text = "One short one. Two is here too! " + "word ".repeat(100).trim() + ". Last."
        val parts = VoiceLogic.chunks(text, 120)
        assertTrue(parts.all { it.length <= 120 }); assertEquals("One short one. Two is here too!", parts.first())
        assertTrue(parts.last().endsWith("Last."))
        assertTrue(VoiceLogic.chunks("   ").isEmpty())
    }

    @Test fun `speech to text posts the wav with model and key and reads the text`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().body("""{"text":" turn on the lights "}""").build()); server.start()
            val stt = RemoteStt(OkHttpClient()) { SttConfig(server.url("/").toString(), "small", "sk") }
            assertEquals("turn on the lights", stt.transcribe(byteArrayOf(1, 2, 3)))
            val r = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", r.url.encodedPath); assertEquals("Bearer sk", r.headers["Authorization"])
            val body = r.body!!.utf8(); assertTrue("small" in body && "speech.wav" in body)
        }
    }

    @Test fun `speech to text reports a refused key in one line`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(401).build()); server.start()
            val e = runCatching { RemoteStt(OkHttpClient()) { SttConfig(server.url("/").toString()) }.transcribe(byteArrayOf(1)) }.exceptionOrNull()
            assertEquals("The speech key was refused", e?.message)
        }
    }

    @Test fun `text to speech asks one request per piece and plays them in order`() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse.Builder().body("mp3-$it").build()) }; server.start()
            val played = ArrayList<String>()
            val speech = RemoteSpeech(OkHttpClient(), File("."), config = { TtsConfig(server.url("/").toString(), "kokoro", "marvin") },
                play = { b, _ -> played += String(b) })
            speech.speak("alpha ".repeat(40).trim() + ". " + "bravo ".repeat(40).trim() + ".")
            assertEquals(2, server.requestCount); assertEquals(listOf("mp3-0", "mp3-1"), played)
            val r = server.takeRequest(); val j = r.body!!.utf8()
            assertEquals("/v1/audio/speech", r.url.encodedPath); assertTrue("\"voice\":\"marvin\"" in j && "\"model\":\"kokoro\"" in j)
        }
    }

    @Test fun `endpoint check passes on a working server and names the problem otherwise`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().body("""{"text":""}""").build())
            server.enqueue(MockResponse.Builder().body("mp3").build())
            server.enqueue(MockResponse.Builder().code(401).build())
            server.start(); val base = server.url("/").toString(); val http = OkHttpClient()
            assertEquals(null, EndpointCheck.stt(http, SttConfig(base)))
            assertEquals(null, EndpointCheck.tts(http, TtsConfig(base)))
            assertEquals("That key was refused.", EndpointCheck.stt(http, SttConfig(base, apiKey = "bad")))
        }
        assertEquals("Enter an address.", EndpointCheck.stt(OkHttpClient(), SttConfig()))
        assertEquals("Can't connect. Check the address.", EndpointCheck.tts(OkHttpClient(), TtsConfig("http://127.0.0.1:1")))
    }
}

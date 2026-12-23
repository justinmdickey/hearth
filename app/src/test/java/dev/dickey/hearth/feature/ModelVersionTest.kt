package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ProfilesApi
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Claude Code models are named with the version they really are ("Opus 5.6"), when it is known. Pure; invented data. */
class ModelVersionTest {
    private fun claude(id: String, name: String, version: String? = null, ran: String? = null, description: String? = null) =
        ModelInfo(id, name, "claude-code", 1_000_000, resolvedModel = ran, description = description, versionName = version)

    @Test fun `a version is read from a full id, and nothing is guessed`() {
        assertEquals("Opus 5.6", ModelFormat.versionName("claude-opus-5-6"))
        assertEquals("Sonnet 5.6", ModelFormat.versionName("claude-sonnet-5-6[1m]"))
        assertEquals("Opus 4.1", ModelFormat.versionName("claude-opus-4-1-20250805"))
        assertEquals("Sonnet 4", ModelFormat.versionName("claude-sonnet-4-20250514"))
        assertEquals("Sonnet 3.5", ModelFormat.versionName("claude-3-5-sonnet-20241022"))
        assertEquals("Haiku 5.5", ModelFormat.versionName("claude-haiku-5.5"))
        for (id in listOf(null, "", "opus", "claude-opus", "claude-opus-latest", "claude-opus-5-6-preview", "gpt-5", "<synthetic>")) assertNull(id, ModelFormat.versionName(id))
    }

    @Test fun `the row is named with the version the server gives, with one line under it`() {
        val opus = claude("opus", "Claude Opus", version = "Opus 5.6", ran = "claude-opus-5-6", description = "Most capable")
        assertEquals("Opus 5.6", ModelFormat.title(opus))
        assertNull("the name is not said twice", ModelFormat.caption(opus))
        assertEquals("Most capable · 1M", ModelFormat.detail(opus))
        assertEquals("the alias is still what is sent", ModelRef("claude-code", "opus"), opus.ref)
    }

    @Test fun `an older server gives only the full id - the version is read from it`() {
        assertEquals("Sonnet 5.5", ModelFormat.title(claude("sonnet", "Claude Sonnet", ran = "claude-sonnet-5-5")))
        assertEquals("Opus 5.5 1M", ModelFormat.title(claude("opus[1m]", "Claude Opus 1M", ran = "claude-opus-5-5[1m]")))
        assertEquals("a full id names itself", "Opus 5.5", ModelFormat.title(claude("claude-opus-5-5", "claude-opus-5-5")))
    }

    @Test fun `unknown version - the plain name, and no second name line`() {
        val haiku = claude("haiku", "Claude Haiku", description = "Fastest")
        assertEquals("Haiku", ModelFormat.title(haiku))
        assertNull(ModelFormat.caption(haiku))
        // An id that cannot be read is shown as it is, never turned into a version.
        val odd = claude("sonnet", "Claude Sonnet", ran = "claude-sonnet-next")
        assertEquals("Sonnet", ModelFormat.title(odd))
        assertEquals("claude-sonnet-next", ModelFormat.caption(odd))
    }

    @Test fun `Opus Plan is two models - it keeps its name, whatever one turn ran as, and its description says both`() {
        val plan = claude("opusplan", "Claude Opus Plan", ran = "claude-sonnet-5-6", description = "Opus 5.6 plans, Sonnet 5.6 does the work")
        assertEquals("Opus Plan", ModelFormat.title(plan))
        assertEquals("Opus 5.6 plans, Sonnet 5.6 does the work · 1M", ModelFormat.detail(plan))
        assertEquals("Opus Plan", ModelFormat.chatLabel(plan.ref, "claude-sonnet-5-6", plan))
        assertEquals("Best available", ModelFormat.title(claude("best", "Claude (best available)", ran = "claude-fable-5-2")))
    }

    @Test fun `other providers are untouched`() {
        val qwen = ModelInfo("qwen4-35b-a3b", "Qwen: Qwen4-35B-A3B", "llm-collective", 262_144)
        assertEquals("Qwen4-35B-A3B", ModelFormat.title(qwen))
        assertEquals("Qwen: Qwen4-35B-A3B", ModelFormat.caption(qwen))
        val viaRouter = ModelInfo("anthropic/claude-opus-5.5", "Anthropic: Claude Opus 5.5", "openrouter", 200_000)
        assertEquals("Opus 5.5", ModelFormat.title(viaRouter))
        assertEquals("Qwen4-35B-A3B", ModelFormat.chatLabel(qwen.ref, null, qwen))
    }

    @Test fun `a chat names the version that answered in it, else the listed one, else the plain name`() {
        val listed = claude("opus", "Claude Opus", version = "Opus 5.6")
        // Finished chat, answered before the alias moved on: the version that really answered.
        assertEquals("Opus 5.5", ModelFormat.chatLabel(listed.ref, "claude-opus-5-5", listed))
        // New chat, or nothing reported yet: the listed version.
        assertEquals("Opus 5.6", ModelFormat.chatLabel(listed.ref, null, listed))
        // Unknown everywhere: the plain name.
        assertEquals("Opus", ModelFormat.chatLabel(ModelRef("claude-code", "opus"), null, null, "Claude Opus"))
        assertEquals("Opus", ModelFormat.chatLabel(ModelRef("claude-code", "opus"), "something-else", claude("opus", "Claude Opus")))
        // A model of another provider never takes a Claude id's name.
        assertEquals("Qwen4", ModelFormat.chatLabel(ModelRef("llm-collective", "qwen4"), "claude-opus-5-5", null, "Qwen4"))
        assertNull(ModelFormat.chatLabel(null, null, null))
        assertEquals("cut for the bar", 18, ModelFormat.chatLabel(ModelRef("x", "a-very-long-model-name-indeed"), null, null)!!.length)
    }

    @Test fun `the server's version name is read, and anything that is not a family and a number is dropped`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val api = ProfilesApi(OkHttpClient()) { ServerConfig(server.url("/").toString(), "tok") }
            server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"models":[
                {"id":"opus","name":"Claude Opus","provider":"claude-code","versionName":"Opus 5.6","resolvedModel":"claude-opus-5-6","description":"Most capable"},
                {"id":"sonnet","name":"Claude Sonnet","provider":"claude-code","versionName":"<b>Sonnet</b> 9000 and a long story"},
                {"id":"haiku","name":"Claude Haiku","provider":"claude-code"}]}""").build())
            val m = api.models(profile = "work")
            assertEquals(listOf("Opus 5.6", null, null), m.map { it.versionName })
            assertEquals(listOf("Opus 5.6", "Sonnet", "Haiku"), m.map(ModelFormat::title))
            assertEquals(listOf("opus", "sonnet", "haiku"), m.map { it.id })
        } finally { server.close() }
    }
}

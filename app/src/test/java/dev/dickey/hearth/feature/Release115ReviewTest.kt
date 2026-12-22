package dev.dickey.hearth.feature

import dev.dickey.hearth.data.ChatProfiles
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.PanelErrors
import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.data.ProfilesRepository
import dev.dickey.hearth.feature.chat.ChatEngine
import dev.dickey.hearth.feature.chat.ChatSheet
import dev.dickey.hearth.feature.chat.DraftPicks
import dev.dickey.hearth.feature.chat.EffortLogic
import dev.dickey.hearth.feature.chat.PanelLogic
import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.net.ProfileException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.15 review fixes that are pure logic: engine detection, chat profiles, draft picks, panels, names. Fake data only. */
class Release115ReviewTest {
    private val claudeLevels = listOf("auto", "low", "medium", "high", "xhigh", "max")

    @Test fun `a Claude Code profile's Thinking choices leave auto to Server default`() {
        val opus = ModelInfo("opus", "Claude Opus", "claude-code", 1_000_000, thinkingLevels = claudeLevels)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), EffortLogic.profileLevels(opus))
        assertEquals("no list: the bridge's levels, still without auto", listOf("low", "medium", "high", "xhigh", "max"), EffortLogic.profileLevels(null))
        assertEquals("the chat's /effort still offers auto", claudeLevels, EffortLogic.levels(opus, ProfileEngines.CLAUDE))
    }

    @Test fun `the engine comes from the stats' model, then the profile, else it is unknown`() {
        assertEquals(true, ChatEngine.durable("llm-collective", null))
        assertEquals(false, ChatEngine.durable("claude-code", ProfileEngines.HEARTH))
        assertEquals("the stats win over the profile", true, ChatEngine.durable("openrouter", ProfileEngines.CLAUDE))
        assertEquals(true, ChatEngine.durable(null, ProfileEngines.HEARTH))
        assertEquals(false, ChatEngine.durable("", ProfileEngines.CLAUDE))
        assertNull(ChatEngine.durable(null, null))
        assertNull("a blank provider is not a durable one", ChatEngine.durable("", null))
    }

    @Test fun `a Claude Code compact may take five minutes, a Hearth one two`() {
        assertEquals(300_000L, ChatEngine.compactTimeoutMs(true))
        assertEquals(120_000L, ChatEngine.compactTimeoutMs(false))
    }

    @Test fun `a chat's profile is its own, the active one for the new chat, and unknown when the list doesn't have it`() {
        val personal = Profile("personal", "Personal")
        val work = Profile("work", "Work", engine = ProfileEngines.CLAUDE)
        val all = listOf(personal, work)
        val chats = listOf(ChatSummary("c1", "Hedge", profileId = "work"), ChatSummary("c2", "Old list", profileId = null), ChatSummary("c3", "Gone", profileId = "archived"))
        assertEquals(work, ChatProfiles.of("c1", chats, all, personal))
        assertEquals(personal, ChatProfiles.of("", chats, all, personal))
        assertEquals("an older list without profiles: the active one", personal, ChatProfiles.of("c2", chats, all, personal))
        assertNull("not in the list: never the active one", ChatProfiles.of("c9", chats, all, personal))
        assertNull("a profile this phone doesn't have", ChatProfiles.of("c3", chats, all, personal))
    }

    @Test fun `model and command lists are kept by profile, or by chat when the profile is unknown`() {
        assertEquals("work", ProfilesRepository.modelKey("work", "c1"))
        assertEquals("chat:c1", ProfilesRepository.modelKey(null, "c1"))
        assertNull(ProfilesRepository.modelKey(null, ""))
        assertNull(ProfilesRepository.modelKey(null, null))
    }

    @Test fun `a picked effort is forgotten once the chat exists, and both picks on a profile switch`() {
        val p = DraftPicks()
        p.profileIs("work")
        p.model.value = ModelRef("claude-code", "opus"); p.effort.value = "max"
        p.profileIs("work")
        assertEquals("same profile again: kept", "max", p.effort.value)
        p.created()
        assertNull(p.effort.value)
        assertEquals("the model stays, as before 1.15", ModelRef("claude-code", "opus"), p.model.value)
        p.effort.value = "low"
        p.profileIs("personal")
        assertNull(p.effort.value); assertNull(p.model.value)
    }

    @Test fun `a panel answer goes only into its own open sheet`() {
        assertTrue(PanelLogic.accepts(ChatSheet.Panel("usage"), "usage"))
        assertFalse("another panel opened meanwhile", PanelLogic.accepts(ChatSheet.Panel("status"), "usage"))
        assertFalse("closed meanwhile", PanelLogic.accepts(null, "usage"))
        assertFalse(PanelLogic.accepts(ChatSheet.Effort, "usage"))
    }

    @Test fun `a missing route and an unknown chat read differently`() {
        assertEquals("This server has no usage panel", PanelErrors.line("usage", ProfileException("Not Found", 404)))
        assertEquals("Usage isn't available for this chat", PanelErrors.line("usage", ProfileException("unknown chat", 404, "not_found")))
        assertEquals("Offline", PanelErrors.line("status", ProfileException("Offline")))
        assertEquals("busy", PanelErrors.line("status", ProfileException("busy", 503, "unavailable")))
    }

    @Test fun `Claude Code's extra aliases get readable short names`() {
        fun n(id: String?, name: String?) = ModelFormat.shortModelName(id, name)
        assertEquals("Opus 1M", n("opus[1m]", null)); assertEquals("Sonnet 1M", n("sonnet[1m]", null)); assertEquals("Fable 1M", n("fable[1m]", null))
        assertEquals("Opus 1M", n("opus[1m]", "Claude Opus 1M"))
        assertEquals("Best available", n("best", null)); assertEquals("Best available", n("best", "Claude (best available)"))
        assertEquals("Opus Plan", n("opusplan", null)); assertEquals("Opus Plan", n("opusplan", "Claude Opus Plan"))
        assertEquals("Opus 5.5 1M", n("claude-opus-5-5[1m]", null))
        assertEquals("Best available", ModelFormat.short("Claude (best available)", "best"))
        assertEquals("the plain ones as before", "Opus", n("opus", "opus"))
    }
}

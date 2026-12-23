package dev.dickey.hearth.feature

import dev.dickey.hearth.data.ProfileEngines
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.EffortLogic
import dev.dickey.hearth.feature.chat.LineKind
import dev.dickey.hearth.feature.chat.ModelLogic
import dev.dickey.hearth.feature.chat.RateLimitLogic
import dev.dickey.hearth.feature.profiles.ModelFormat
import dev.dickey.hearth.model.ClaudeParse
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.RateLimitInfo
import dev.dickey.hearth.model.RateWindow
import dev.dickey.hearth.net.parseObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset

/** 1.15: which models a profile shows, /model and /effort arguments, the plan-limit line. Pure, fake data only. */
class Release115LogicTest {
    private val opus = ModelInfo("opus", "Opus", "claude-code", 200_000, available = true, resolvedModel = "claude-opus-5-5", description = "Most capable")
    private val sonnet = ModelInfo("sonnet", "Sonnet", "claude-code", 200_000)
    private val qwen = ModelInfo("qwen4-35b-a3b", "Qwen: Qwen4-35B-A3B", "llm-collective", 262_144, thinkingLevels = listOf("off", "low", "high"))
    private val glm = ModelInfo("glm-4.6", "Z.ai: GLM 4.6", "openrouter", 200_000)

    @Test fun `a Claude Code profile shows only claude-code models, even from an older server`() {
        // New server: ?profile= already filtered.
        assertEquals(listOf(opus, sonnet), ModelLogic.forProfile(ProfileEngines.CLAUDE, listOf(opus, sonnet), listOf(qwen)))
        // Older server: it ignored ?profile= and answered every model.
        assertEquals(listOf(opus), ModelLogic.forProfile(ProfileEngines.CLAUDE, listOf(qwen, opus, glm), emptyList()))
        // Not loaded yet: the plain list, filtered.
        assertEquals(listOf(sonnet), ModelLogic.forProfile(ProfileEngines.CLAUDE, null, listOf(qwen, sonnet)))
        // Nothing at all: the built-in four.
        assertEquals(listOf("opus", "sonnet", "haiku", "fable"), ModelLogic.forProfile(ProfileEngines.CLAUDE, null, listOf(qwen)).map { it.id })
    }

    @Test fun `a Hearth profile shows what the server gave, as before`() {
        assertEquals(listOf(qwen, glm), ModelLogic.forProfile(ProfileEngines.HEARTH, null, listOf(qwen, glm)))
        assertEquals(listOf(qwen), ModelLogic.forProfile(ProfileEngines.HEARTH, listOf(qwen), listOf(qwen, glm)))
        assertEquals(listOf(qwen, glm), ModelLogic.forProfile(null, emptyList(), listOf(qwen, glm)))
    }

    @Test fun `model by name`() {
        val all = listOf(opus, sonnet, qwen, glm)
        assertEquals(opus, ModelLogic.resolve("OPUS", all, ProfileEngines.CLAUDE))
        assertEquals(qwen, ModelLogic.resolve("qwen", all, ProfileEngines.HEARTH))
        assertEquals(glm, ModelLogic.resolve("GLM 4.6", all, ProfileEngines.HEARTH))
        assertNull(ModelLogic.resolve("nothing-like-it", all, ProfileEngines.HEARTH))
        assertNull("ambiguous", ModelLogic.resolve("o", all, ProfileEngines.HEARTH))
        val full = ModelLogic.resolve("claude-sonnet-5-1[1m]", all, ProfileEngines.CLAUDE)!!
        assertEquals(ModelRef("claude-code", "claude-sonnet-5-1[1m]"), full.ref)
        assertNull("a full id is only passed on for Claude Code", ModelLogic.resolve("claude-sonnet-5-1", all, ProfileEngines.HEARTH))
        assertEquals(sonnet, ModelLogic.find(ModelRef("claude-code", "sonnet"), all))
    }

    @Test fun `effort levels and arguments`() {
        assertEquals(EffortLogic.CLAUDE_LEVELS, EffortLogic.levels(null, ProfileEngines.CLAUDE))
        assertEquals("pi's off and minimal never show for Claude", listOf("low", "high"), EffortLogic.levels(ModelInfo("x", "X", "claude-code", null, thinkingLevels = listOf("off", "minimal", "low", "high")), ProfileEngines.CLAUDE))
        assertEquals(listOf("off", "low", "high"), EffortLogic.levels(qwen, ProfileEngines.HEARTH))
        assertEquals("xhigh", EffortLogic.resolve("XHigh", EffortLogic.CLAUDE_LEVELS))
        assertNull(EffortLogic.resolve("turbo", EffortLogic.CLAUDE_LEVELS))
        assertEquals("Effort: extra high", EffortLogic.doneLine("xhigh"))
        assertEquals("No effort called turbo; try low, high", EffortLogic.unknownLine("turbo", listOf("low", "high")))
    }

    @Test fun `the picker row shows the version in its name and the description`() {
        // 1.28.1: the version is read from the full id and is the row's name; the id is no longer a second line.
        assertEquals("Opus 5.5", ModelFormat.title(opus))
        assertNull(ModelFormat.caption(opus))
        assertEquals("Most capable · 200K", ModelFormat.detail(opus))
        assertNull(ModelFormat.caption(sonnet))
        assertEquals("Qwen: Qwen4-35B-A3B", ModelFormat.caption(qwen))
        assertEquals("262K", ModelFormat.detail(qwen))
    }

    // Thu 2026-11-26 09:00 UTC and Mon 2026-11-30 06:00 UTC.
    private val thu9 = 1795683600L
    private val mon6 = 1796018400L
    /** Wed 2026-11-25 12:00 UTC: before both resets. */
    private val wedNoon = 1795608000_000L

    @Test fun `the limit line shows only while Claude warns or refuses`() {
        val utc = ZoneOffset.UTC
        assertEquals("Thu 9:00 AM", RateLimitLogic.resetTime(thu9, utc))
        val warn = RateLimitInfo("allowed_warning", "seven_day", 0.92, thu9, sevenDay = RateWindow(0.92, thu9))
        assertEquals("Weekly limit 92% · resets Thu 9:00 AM", RateLimitLogic.line(warn, utc, wedNoon))
        assertEquals("5-hour limit reached · resets Mon 6:00 AM", RateLimitLogic.line(RateLimitInfo("rejected", "five_hour", fiveHour = RateWindow(1.0, mon6)), utc, wedNoon))
        assertEquals("the fuller window when the type is unknown", "Weekly limit 81%", RateLimitLogic.line(RateLimitInfo("allowed_warning", fiveHour = RateWindow(0.2), sevenDay = RateWindow(0.81)), utc, wedNoon))
        assertNull(RateLimitLogic.line(warn.copy(status = "allowed"), utc, wedNoon))
        assertNull(RateLimitLogic.line(null, utc, wedNoon))
    }

    @Test fun `the limit line goes once its reset time has passed`() {
        val utc = ZoneOffset.UTC
        val warn = RateLimitInfo("allowed_warning", "seven_day", 0.92, thu9, sevenDay = RateWindow(0.92, thu9))
        assertEquals("Weekly limit 92% · resets Thu 9:00 AM", RateLimitLogic.line(warn, utc, thu9 * 1000 - 60_000))
        assertNull("at the reset", RateLimitLogic.line(warn, utc, thu9 * 1000))
        assertNull("after it", RateLimitLogic.line(warn, utc, thu9 * 1000 + 3_600_000))
        // The window's own reset counts when the top-level one is missing.
        assertNull(RateLimitLogic.line(RateLimitInfo("rejected", "five_hour", fiveHour = RateWindow(1.0, thu9)), utc, thu9 * 1000 + 1))
        // No reset time at all: a warning seen (at) longer ago than its window is old news; without `at` it stays.
        val bare = RateLimitInfo("allowed_warning", "five_hour", 0.9)
        assertEquals("5-hour limit 90%", RateLimitLogic.line(bare, utc, wedNoon))
        assertEquals("5-hour limit 90%", RateLimitLogic.line(bare.copy(at = wedNoon - 3_600_000), utc, wedNoon))
        assertNull(RateLimitLogic.line(bare.copy(at = wedNoon - 6 * 3_600_000), utc, wedNoon))
        assertEquals("a weekly window lasts a week", "Weekly limit 90%", RateLimitLogic.line(bare.copy(rateLimitType = "seven_day", at = wedNoon - 6 * 3_600_000), utc, wedNoon))
    }

    @Test fun `the stats' rate limit carries when it was seen, and may not`() {
        val r = ClaudeParse.rateLimit(parseObject("""{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.8,"resetsAt":1795683600,"at":1795608000123}"""))!!
        assertEquals(1795608000123L, r.at)
        assertNull(ClaudeParse.rateLimit(parseObject("""{"status":"allowed"}"""))!!.at)
        assertEquals("a float is read too", 1795608000000L, ClaudeParse.rateLimit(parseObject("""{"status":"allowed","at":1.795608E12}"""))!!.at)
    }

    @Test fun `rate limit info parses leniently`() {
        val r = ClaudeParse.rateLimit(parseObject("""{"status":"allowed_warning","rateLimitType":"seven_day","utilization":0.37,"resetsAt":1793512800,"fiveHour":{"utilization":0.02,"resetsAt":1793007600},"sevenDay":{"utilization":0.37,"resetsAt":1793512800},"overageStatus":"rejected","isUsingOverage":false,"extra":1}"""))!!
        assertEquals("seven_day", r.rateLimitType); assertEquals(0.37, r.utilization!!, 0.0001); assertEquals(1793512800L, r.resetsAt)
        assertEquals(0.02, r.fiveHour!!.utilization!!, 0.0001); assertEquals("rejected", r.overageStatus)
        assertNull(ClaudeParse.rateLimit(parseObject("""{"utilization":0.5}""")))
        assertNull(ClaudeParse.rateLimit(null))
    }

    @Test fun `a quiet line after a command, an error still wins`() {
        assertEquals(LineKind.Quiet, ChatLogic.composerLine(null, false, 0, null, quiet = "Effort: high")!!.kind)
        assertEquals(LineKind.Error, ChatLogic.composerLine(null, false, 0, "Offline", quiet = "Effort: high")!!.kind)
        assertNull(ChatLogic.composerLine(null, false, 0, null))
    }
}

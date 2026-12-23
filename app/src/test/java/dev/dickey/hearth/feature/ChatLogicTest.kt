package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.LastRun
import dev.dickey.hearth.feature.chat.LineKind
import dev.dickey.hearth.feature.chat.ImageLogic
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLogicTest {
    private fun step(n: Int, status: StepStatus = StepStatus.Done) = StepItem("t:$n", StepKind.Tool, "x", status = status)

    @Test fun `a run of steps collapses into one Working row`() {
        val t = Transcript(items = listOf(UserItem("u", "go")) + (1..9).map { step(it) })
        val rows = ChatLogic.rows(t, null)
        val group = rows.filterIsInstance<Row.Working>().single()
        assertEquals(9, group.steps.size)
        assertEquals(0, rows.count { it is Row.Message && it.item is StepItem })
        assertEquals("Work done", ChatLogic.workingLabel(group.state))
    }

    @Test fun `opening the Working row expands the one card, steps inside it`() {
        val t = Transcript(items = (1..4).map { step(it) })
        val group = ChatLogic.rows(t, null).filterIsInstance<Row.Working>().single()
        assertTrue(!group.expanded)
        val opened = ChatLogic.rows(t, null, setOf(group.key))
        val card = opened.filterIsInstance<Row.Working>().single()
        assertTrue(card.expanded)
        assertEquals(4, card.steps.size)
        assertEquals(0, opened.count { it is Row.Message })
    }

    @Test fun `a live step stays inside the Working row, labelled Working`() {
        val t = Transcript(items = (1..5).map { step(it) } + step(6, StepStatus.Running), running = true)
        val rows = ChatLogic.rows(t, null)
        val group = rows.filterIsInstance<Row.Working>().single()
        assertEquals(6, group.steps.size)
        assertEquals("Working", ChatLogic.workingLabel(group.state))
        assertEquals(0, rows.count { it is Row.Message && it.item is StepItem })
    }

    @Test fun `a failed step is counted beside the steps, and the label stays Work done`() {
        val failed = ChatLogic.rows(Transcript(items = listOf(step(1), step(2, StepStatus.Failed))), null).filterIsInstance<Row.Working>().single()
        assertEquals("Work done", ChatLogic.workingLabel(failed.state))
        assertEquals("2 steps · 1 error", ChatLogic.workingMeta(failed.items, failed.state))
        assertEquals("2 steps · 42s", ChatLogic.workingMeta(listOf(step(1).copy(startedAt = 0L), step(2).copy(endedAt = 42_000L)), now = 42_000L))
        assertEquals("2 steps", ChatLogic.workingMeta(listOf(step(1), step(2))))
    }

    @Test fun `a single step also collapses`() {
        val rows = ChatLogic.rows(Transcript(items = listOf(step(1))), null)
        assertEquals(1, rows.filterIsInstance<Row.Working>().size)
    }

    @Test fun `a short note between steps joins the Working group, the reply stays out`() {
        val t = Transcript(items = listOf(step(1), AssistantItem("a:1", "mid"), step(2), AssistantItem("a:2", "Done.")))
        val group = ChatLogic.rows(t, null).filterIsInstance<Row.Working>().single()
        assertEquals(listOf("t:1", "a:1", "t:2"), group.items.map { it.key })
        assertEquals(listOf("a:2"), ChatLogic.rows(t, null).filterIsInstance<Row.Message>().map { it.key })
    }

    @Test fun `opening then closing the Working row re-collapses it`() {
        val t = Transcript(items = listOf(step(1), AssistantItem("a:1", "mid"), step(2), AssistantItem("a:2", "Done.")))
        val group = ChatLogic.rows(t, null).filterIsInstance<Row.Working>().single()
        assertTrue(ChatLogic.rows(t, null, setOf(group.key)).filterIsInstance<Row.Working>().single().expanded)
        val closed = ChatLogic.rows(t, null, emptySet())
        assertEquals(1, closed.filterIsInstance<Row.Working>().size)
        assertTrue(!closed.filterIsInstance<Row.Working>().single().expanded)
        assertEquals(1, closed.count { it is Row.Message })
    }

    @Test fun `the opening ack and the final reply stay outside the Working group`() {
        val t = Transcript(items = listOf(
            UserItem("u", "go"),
            AssistantItem("a:ack", "Sounds good — I'll start that now."),
            step(1), AssistantItem("a:mid", "Checking things."), step(2),
            AssistantItem("a:final", "Done."),
        ))
        val rows = ChatLogic.rows(t, null)
        assertEquals(listOf("fresh", "u", "a:ack", "working:t:1", "a:final"), rows.map { it.key })
        val group = rows.filterIsInstance<Row.Working>().single()
        assertEquals(listOf("t:1", "a:mid", "t:2"), group.items.map { it.key })
    }

    @Test fun `assistant text with no step after it is the final reply, not grouped`() {
        val t = Transcript(items = listOf(step(1), AssistantItem("a:1", "Done.")))
        assertEquals(listOf("fresh", "working:t:1", "a:1"), ChatLogic.rows(t, null).map { it.key })
    }

    @Test fun `the away divider sits above the first unseen item and the list opens there`() {
        val t = Transcript(items = listOf(UserItem("u", "q"), AssistantItem("a1", "old"), AssistantItem("a2", "new")))
        val rows = ChatLogic.rows(t, "a2")
        assertEquals(listOf("fresh", "u", "a1", "away", "a2"), rows.map { it.key })
        assertEquals(3, ChatLogic.openIndex(rows))
        assertEquals(2, ChatLogic.openIndex(ChatLogic.rows(Transcript(items = listOf(UserItem("u", "q"), AssistantItem("a1", "x"))), null)))
    }

    @Test fun `the New line comes first, with the time of the first message when known`() {
        val rows = ChatLogic.rows(Transcript(items = listOf(UserItem("u:1764590000000", "q"))), null)
        assertEquals(Row.Fresh(1764590000000L), rows.first())
        assertTrue(ChatLogic.rows(Transcript(), null).isEmpty())
    }

    @Test fun `old conversations sit above the New line, each under its own line`() {
        val old = Transcript(items = listOf(UserItem("u:1", "old q"), AssistantItem("a:1:0", "old a")))
        val now = Transcript(items = listOf(UserItem("u:2", "new q")))
        assertEquals(listOf("fresh:h0", "u:1", "a:1:0", "fresh", "u:2"), ChatLogic.rows(now, null, history = listOf(old)).map { it.key })
    }

    @Test fun `queued texts show at the end`() {
        val rows = ChatLogic.rows(Transcript(items = listOf(UserItem("u", "q")), queued = listOf("later")), null)
        assertEquals("later", (rows.last() as Row.Queued).text)
    }

    @Test fun `the line above the field carries one thing at a time`() {
        assertNull(ChatLogic.composerLine(null, false, 0, null))
        val run = ChatLogic.composerLine(null, true, 13, null)!!
        assertEquals("Working · 13 s", run.text); assertEquals("Stop", run.action); assertEquals(LineKind.Run, run.kind)
        assertEquals("Working · 2 min", ChatLogic.composerLine(null, true, 130, null)!!.text)
        assertEquals(LineKind.Offline, ChatLogic.composerLine("Offline", true, 5, null)!!.kind)        // offline wins over a run
        val mic = ChatLogic.composerLine("Offline", true, 5, ChatLogic.MIC_OFF)!!
        assertEquals("Open settings", mic.action); assertEquals(LineKind.Mic, mic.kind)                  // a notice you just caused wins
        assertEquals(LineKind.Error, ChatLogic.composerLine(null, false, 0, "Too large")!!.kind)
    }

    @Test fun `images shrink to the longest side and never grow`() {
        assertEquals(1568 to 1176, ImageLogic.target(4000, 3000))
        assertEquals(1176 to 1568, ImageLogic.target(3000, 4000))
        assertEquals(800 to 600, ImageLogic.target(800, 600))
    }

    @Test fun `markdown blocks`() {
        val b = Markdown.parse("# Title\n\nSome **bold** and `code` and [a link](http://x.y).\n\n- one\n- two\n\n1. first\n\n```kotlin\nval x = 1\n```\n\n> quoted")
        assertTrue(b[0] is MdBlock.Heading)
        val p = (b[1] as MdBlock.Para).spans
        assertTrue(p.any { it.bold && it.text == "bold" }); assertTrue(p.any { it.code && it.text == "code" }); assertTrue(p.any { it.link == "http://x.y" && it.text == "a link" })
        assertEquals(2, b.count { it is MdBlock.Item && it.marker == "•" }); assertTrue(b.any { it is MdBlock.Item && it.marker == "1." })
        assertEquals("val x = 1", b.filterIsInstance<MdBlock.Code>().single().text)
        assertTrue(b.last() is MdBlock.Quote)
    }

    @Test fun `an unclosed fence or star does not crash and keeps the text`() {
        assertEquals("a * b", Markdown.inline("a * b").joinToString("") { it.text })
        assertEquals("x", Markdown.parse("```\nx").filterIsInstance<MdBlock.Code>().single().text)
    }

    @Test fun `the context bar is the whole window with a free rest`() {
        val b = ChatLogic.barSegments(listOf("system" to 5_000L, "tools" to 2_000L, "messages" to 1_300L, "images" to 0L), 262_144L)
        assertEquals(listOf("system", "tools", "messages"), b.parts.map { it.first })
        assertEquals(5_000f / 262_144f, b.parts[0].second, 1e-6f)
        assertEquals(1f, b.parts.sumOf { it.second.toDouble() }.toFloat() + b.free, 1e-5f)
        assertEquals(262_144L - 8_300L, b.freeTokens)
    }

    @Test fun `without a known window the bar fills with the parts as before`() {
        val b = ChatLogic.barSegments(listOf("system" to 1_000L, "messages" to 3_000L), null)
        assertEquals(0f, b.free, 0f); assertNull(b.freeTokens)
        assertEquals(0.25f, b.parts[0].second, 1e-6f); assertEquals(0.75f, b.parts[1].second, 1e-6f)
    }

    @Test fun `parts above the window do not make a negative free`() {
        val b = ChatLogic.barSegments(listOf("messages" to 300L), 200L)
        assertEquals(0f, b.free, 0f); assertEquals(0L, b.freeTokens)
        assertEquals(1f, b.parts.single().second, 1e-6f)
    }

    @Test fun `model names lose their vendor prefix`() {
        fun n(id: String?, name: String?) = dev.dickey.hearth.feature.profiles.ModelFormat.shortModelName(id, name)
        assertEquals("Opus 5.5", n("anthropic/claude-opus-5.5", "Anthropic: Claude Opus 5.5"))
        assertEquals("Opus 5.5", n("anthropic/claude-opus-5.5", null))
        assertEquals("Qwen4-35B-A3B", n("qwen/qwen4-35b-a3b", "Qwen: Qwen4-35B-A3B"))
        assertEquals("Qwen4-35B-A3B", n(null, "Qwen: Qwen4-35B-A3B"))
        assertEquals("Auto", n("justin-dickey/auto", null))
        listOf("opus", "sonnet", "haiku", "fable").forEach { assertEquals(it.replaceFirstChar { c -> c.uppercase() }, n(it, it)) }
        assertEquals("GPT-5", n("openai/gpt-5", "OpenAI: GPT-5"))
        assertEquals("Gemini 3 Pro", n("google/gemini-3-pro", "Google: Gemini 3 Pro"))
        assertEquals("Llama 4 Maverick", n("meta-llama/llama-4-maverick", "Meta: Llama 4 Maverick"))
        assertEquals("DeepSeek V4", n("deepseek/deepseek-v4", "DeepSeek: DeepSeek V4"))
        assertEquals("Grok 5", n("x-ai/grok-5", "xAI: Grok 5"))
        assertEquals("Kimi K3", n("moonshotai/kimi-k3", "MoonshotAI: Kimi K3"))
        assertEquals("GLM 4.6", n("z-ai/glm-4.6", "Z.ai: GLM 4.6"))
        assertEquals("MiniMax M2", n("minimax/minimax-m2", "MiniMax: MiniMax M2"))
        assertEquals("Mistral Large 3", n("mistralai/mistral-large-3", "Mistral: Mistral Large 3"))
        assertNull(n(null, null))
    }

    @Test fun `model families pick the right logo`() {
        fun f(id: String?, name: String? = null, p: String? = null) = dev.dickey.hearth.ui.components.ModelFamilies.of(id, name, p)
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Claude, f("anthropic/claude-opus-5.5")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Claude, f("sonnet"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Qwen, f("qwen/qwen4-35b-a3b")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.OpenAI, f("openai/gpt-5"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Gemini, f("google/gemini-3-pro")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Llama, f("meta-llama/llama-4-maverick"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Mistral, f("mistralai/mistral-large-3")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.DeepSeek, f("deepseek/deepseek-v4"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Grok, f("x-ai/grok-5")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Kimi, f("moonshotai/kimi-k3"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Glm, f("z-ai/glm-4.6")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.MiniMax, f("minimax/minimax-m2"))
        assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Other, f("justin-dickey/auto")); assertEquals(dev.dickey.hearth.ui.components.ModelFamily.Other, f(null))
    }

    @Test fun `last run line formats speed tokens and seconds`() {
        assertEquals("42 tok/s · 1,240 tokens · 29s", ChatLogic.lastRunLine(LastRun(42, 1240, 29)))
        assertEquals("7 tok/s · 96 tokens · 14s", ChatLogic.lastRunLine(LastRun(7, 96, 14)))
    }
}

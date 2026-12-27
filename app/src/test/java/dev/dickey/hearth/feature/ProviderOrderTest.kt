package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.profiles.ProviderOrder
import dev.dickey.hearth.ui.components.ModelFamilies
import dev.dickey.hearth.ui.components.ModelFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ghost first, then Claude, then the rest by name; a model or provider takes its vendor's family. Pure. */
class ProviderOrderTest {
    private data class P(val id: String, val name: String)

    @Test fun `ghost is first by id, by name, or as llm-collective`() {
        assertTrue(ProviderOrder.isGhost("ghost", "Ghost"))
        assertTrue(ProviderOrder.isGhost("llm-collective", "LLM Collective"))
        assertTrue(ProviderOrder.isGhost("mine", "Ghost box"))
        assertFalse(ProviderOrder.isGhost("openrouter", "OpenRouter"))
        assertEquals(0, ProviderOrder.rank("llm-collective"))
        assertEquals(1, ProviderOrder.rank("claude-code"))
        assertEquals(2, ProviderOrder.rank("openrouter"))
    }

    @Test fun `sorted puts ghost then claude then the rest by name`() {
        val sorted = ProviderOrder.sorted(
            listOf(P("openrouter", "OpenRouter"), P("claude-code", "Claude Code"), P("zebra", "Zebra"), P("llm-collective", "LLM Collective"), P("acme", "Acme")),
            { it.id }, { it.name },
        )
        assertEquals(listOf("llm-collective", "claude-code", "acme", "openrouter", "zebra"), sorted.map { it.id })
    }

    @Test fun `a provider takes its vendor family, ghost takes Local`() {
        assertEquals(ModelFamily.Claude, ModelFamilies.of(null, "Claude Code", "claude-code"))
        assertEquals(ModelFamily.OpenRouter, ModelFamilies.of(null, "OpenRouter", "openrouter"))
        assertEquals(ModelFamily.Local, ModelFamilies.of(null, "LLM Collective", "llm-collective"))
        assertEquals(ModelFamily.Qwen, ModelFamilies.of("qwen4-35b-a3b", "Qwen4", "llm-collective"))
        assertEquals(ModelFamily.DeepSeek, ModelFamilies.of(null, "DeepSeek", "deepseek"))
        assertEquals(ModelFamily.Other, ModelFamilies.of(null, "My box", "my-box"))
    }
}
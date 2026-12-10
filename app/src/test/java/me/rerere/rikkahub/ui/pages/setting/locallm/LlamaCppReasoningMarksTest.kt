package me.rerere.rikkahub.ui.pages.setting.locallm

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.locallm.LocalRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A llama.cpp model is marked REASONING only where it can think: its GGUF's chat template decides
 * when it can be read, at install or import; the catalog tag stands in when it cannot. The one-time
 * pass over installed models only takes the mark off.
 */
class LlamaCppReasoningMarksTest {

    private val catalogThinker = "LFM3-1.7B-QAD-Q4_0.gguf"

    @Test
    fun `the template decides over the catalog tag when it could be read`() {
        assertFalse(
            "tagged thinking, but the template cannot",
            ModelAbility.REASONING in deriveLocalModelCapabilities(LocalRuntime.LlamaCpp, catalogThinker, templateThinks = false).abilities,
        )
        assertTrue(
            "an imported file whose template thinks",
            ModelAbility.REASONING in deriveLocalModelCapabilities(LocalRuntime.LlamaCpp, "imported-thinker.gguf", templateThinks = true).abilities,
        )
        // Both still take tools.
        assertTrue(ModelAbility.TOOL in deriveLocalModelCapabilities(LocalRuntime.LlamaCpp, catalogThinker, templateThinks = false).abilities)
    }

    @Test
    fun `an unreadable template leaves the catalog tag in charge`() {
        assertEquals(
            listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            deriveLocalModelCapabilities(LocalRuntime.LlamaCpp, catalogThinker, templateThinks = null).abilities,
        )
        assertEquals(
            listOf(ModelAbility.TOOL),
            deriveLocalModelCapabilities(LocalRuntime.LlamaCpp, "imported.gguf", templateThinks = null).abilities,
        )
    }

    @Test
    fun `the one-time pass only takes the mark off a model whose template cannot think`() {
        val marked = Model(modelId = "imported.gguf", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))

        assertEquals(listOf(ModelAbility.TOOL), withoutUnrealReasoning(marked, templateThinks = false).abilities)
        // The rest of the model is kept: the same entry, edited in place.
        assertEquals(marked.id, withoutUnrealReasoning(marked, templateThinks = false).id)
        assertSame("unreadable: kept", marked, withoutUnrealReasoning(marked, templateThinks = null))
        assertSame("thinks: kept", marked, withoutUnrealReasoning(marked, templateThinks = true))
        // It never adds a mark.
        val plain = Model(modelId = "plain.gguf", abilities = listOf(ModelAbility.TOOL))
        assertSame(plain, withoutUnrealReasoning(plain, templateThinks = true))
    }
}

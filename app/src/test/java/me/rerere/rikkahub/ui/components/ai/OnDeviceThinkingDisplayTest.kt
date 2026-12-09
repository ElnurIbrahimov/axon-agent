package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * On a model on the phone, Auto means no thinking, so the chat input shows Off there. The level
 * stored is the assistant's, shared with its cloud models, and stays as it was.
 */
class OnDeviceThinkingDisplayTest {

    @Test
    fun `Auto shows as Off on a model on the phone, and only there`() {
        assertEquals(ReasoningLevel.OFF, shownReasoningLevel(ReasoningLevel.AUTO, onDevice = true))
        assertEquals(ReasoningLevel.AUTO, shownReasoningLevel(ReasoningLevel.AUTO, onDevice = false))
        // A level he picked shows as picked.
        assertEquals(ReasoningLevel.HIGH, shownReasoningLevel(ReasoningLevel.HIGH, onDevice = true))
        assertEquals(ReasoningLevel.LOW, shownReasoningLevel(ReasoningLevel.LOW, onDevice = true))
        assertEquals(ReasoningLevel.OFF, shownReasoningLevel(ReasoningLevel.OFF, onDevice = true))
    }

    @Test
    fun `the plus sheet shows Off for a local model without touching the assistant's level`() {
        val local = Model(modelId = "local-3b.gguf", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
        val cloud = Model(modelId = "cloud-chat", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
        val assistant = Assistant(name = "Mira", reasoningLevel = ReasoningLevel.AUTO)
        val onPhone = Settings(
            providers = listOf(
                ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(local)),
                ProviderSetting.OpenAI(name = "Cloud", models = listOf(cloud)),
            ),
            assistants = listOf(assistant),
            assistantId = assistant.id,
            chatModelId = local.id,
        )

        assertEquals(ReasoningLevel.OFF, composerModes(onPhone, enableSearch = false, researchDepth = null).reasoningLevel)
        assertEquals("stored as it was", ReasoningLevel.AUTO, onPhone.getCurrentAssistant().reasoningLevel)
        // The same assistant on its cloud model shows its Auto.
        val inCloud = onPhone.copy(chatModelId = cloud.id)
        assertEquals(ReasoningLevel.AUTO, composerModes(inCloud, enableSearch = false, researchDepth = null).reasoningLevel)
    }
}

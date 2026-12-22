package me.rerere.rikkahub.data.datastore

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Picking a model in one chat no longer changes it for every chat of that assistant. */
class ConversationModelTest {

    private val flash = Model(modelId = "deepseek-flash", displayName = "flash")
    private val grok = Model(modelId = "grok-4.7", displayName = "grok")
    private val assistant = Assistant(name = "Marianne", chatModelId = flash.id)
    private val stored = Settings(
        assistantId = assistant.id,
        assistants = listOf(assistant),
        providers = listOf(ProviderSetting.OpenAI(models = listOf(flash, grok))),
    )

    @Test
    fun `the chat's pick shows as the current model`() {
        assertEquals(grok.id, stored.forConversation(grok.id).getCurrentChatModel()?.id)
        assertSame("no pick, nothing changes", stored, stored.forConversation(null))
        assertEquals(flash.id, stored.getCurrentChatModel()?.id)
    }

    @Test
    fun `editing settings from the chat never saves the chat's pick as the default`() {
        val view = stored.forConversation(grok.id)
        val edited = view.copy(assistants = view.assistants.map { it.copy(name = "Marianne 2") })
        val saved = edited.withoutConversationModel(stored, grok.id)
        assertEquals(flash.id, saved.assistants.single().chatModelId)
        assertEquals("Marianne 2", saved.assistants.single().name)
    }

    @Test
    fun `editing the assistant from a chat keeps the assistant's own default model`() {
        val edited = stored.forConversation(grok.id).assistants.single().copy(reasoningLevel = ReasoningLevel.HIGH)
        val saved = stored.withAssistantEdited(edited).assistants.single()
        assertEquals(flash.id, saved.chatModelId)
        assertEquals(ReasoningLevel.HIGH, saved.reasoningLevel)
    }

    @Test
    fun `an assistant that follows the global default goes on following it`() {
        val following = stored.copy(assistants = listOf(assistant.copy(chatModelId = null)))
        val edited = following.forConversation(grok.id).assistants.single().copy(micLanguage = "az")
        assertNull(following.withAssistantEdited(edited).assistants.single().chatModelId)
    }
}

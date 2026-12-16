package me.rerere.rikkahub.web.routes

import kotlin.uuid.Uuid
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B8b W10/W11: the browser keeps its own assistant and per-chat model, and asks for a chat grant
 * only where the phone's card offers one. (Replaces the text pin on the search route: the scope it
 * passes is this function's answer.)
 */
class WebParityRoutesTest {

    private val phones = Assistant(name = "Phone's")
    private val other = Assistant(name = "Browser's")
    private val chatModel = Model(modelId = "chat-1")
    private val embedding = Model(modelId = "embed-1", type = ModelType.EMBEDDING)
    private val switchedOff = Model(modelId = "off-1")
    private val settings = Settings(
        assistantId = phones.id,
        assistants = listOf(phones, other),
        providers = listOf(
            ProviderSetting.OpenAI(models = listOf(chatModel, embedding)),
            ProviderSetting.OpenAI(enabled = false, models = listOf(switchedOff)),
        ),
    )

    @Test
    fun `lists follow the browser's assistant, or the phone's when it names none`() {
        assertEquals(phones.id, webAssistantScope(settings, null))
        assertEquals(phones.id, webAssistantScope(settings, "  "))
        assertEquals(other.id, webAssistantScope(settings, other.id.toString()))
    }

    @Test
    fun `an unknown assistant is refused, never widened`() {
        assertThrows(BadRequestException::class.java) { webAssistantScope(settings, Uuid.random().toString()) }
        assertThrows(BadRequestException::class.java) { webAssistantScope(settings, "not-an-id") }
    }

    @Test
    fun `the events stream reads an unknown pick as none`() {
        assertEquals(other.id, webAssistantPickOrNull(settings, other.id.toString()))
        assertNull(webAssistantPickOrNull(settings, Uuid.random().toString()))
        assertNull(webAssistantPickOrNull(settings, "not-an-id"))
        assertNull(webAssistantPickOrNull(settings, null))
    }

    @Test
    fun `a chat's model must be a chat model that exists`() {
        assertEquals(chatModel.id, webChatModelId(settings, chatModel.id.toString()))
        assertThrows(NotFoundException::class.java) { webChatModelId(settings, Uuid.random().toString()) }
        assertThrows(BadRequestException::class.java) { webChatModelId(settings, embedding.id.toString()) }
    }

    @Test
    fun `a chat grant is refused where the card offers none`() {
        fun tool(name: String) = UIMessagePart.Tool(toolCallId = "c", toolName = name, input = "{}")
        assertTrue("nothing pending", webChatGrantRefused(null))
        assertTrue(webChatGrantRefused(tool("calendar_delete_event")))
        assertTrue(webChatGrantRefused(tool("mcp_add")))
        assertFalse(webChatGrantRefused(tool("web_fetch")))
    }

    @Test
    fun `a chat's model on a provider that is turned off is refused plainly`() {
        val refused = assertThrows(ConflictException::class.java) { webChatModelId(settings, switchedOff.id.toString()) }
        assertEquals("That model's provider is turned off on the phone", refused.message)
    }

    @Test
    fun `an incognito chat is absent from the web, live or stored`() {
        val plain = Conversation(assistantId = phones.id, messageNodes = emptyList())
        val incognito = plain.copy(isEphemeral = true)
        assertFalse(incognitoForWeb(plain, plain))
        assertFalse(incognitoForWeb(null, null))
        assertTrue("live", incognitoForWeb(incognito, null))
        assertTrue("stored", incognitoForWeb(null, incognito))
    }

    @Test
    fun `the events stream reads the browser's pick against the real settings, not the placeholder`() = runBlocking {
        val flow = MutableStateFlow(Settings.dummy())
        val scope = async { eventsAssistantScope(flow, other.id.toString()).first() }
        delay(50)
        flow.value = settings
        assertEquals(other.id, withTimeout(5_000) { scope.await() })
    }
}

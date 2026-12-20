package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * B9 (ledger: TimeReminderTransformer). The opt-in time reminder is a user turn of its own before
 * his message, so an ordinary 1:1 sent two user turns in a row. Strict local chat templates
 * (llama.cpp's, on the phone or a server on his network) refuse that. For a local model the two
 * become one user turn on the wire; a cloud request keeps them apart, byte for byte, so its cached
 * prefix holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalTemplateTurnsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun UIMessage.textOf() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    /** One turn with the time reminder on, as ChatService runs it (the transformer included). */
    private fun requestFor(baseUrl: String): List<UIMessage> = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(text("noted")), baseUrl = baseUrl)
        harness.loop.generateText(
            settings = harness.settings,
            model = harness.model,
            messages = listOf(UIMessage.user("what is on my list today?")),
            inputTransformers = listOf(TimeReminderTransformer),
            assistant = harness.assistant.copy(enableTimeReminder = true),
            tools = emptyList(),
            isToolAutoApproved = { _, _, _ -> false },
            isHeadlessPerCallConsentBlock = { _, _ -> false },
        ).collect()
        harness.provider.requests.single()
    }

    @Test
    fun `a model on his own network gets the reminder inside his message`() {
        val request = requestFor("http://192.168.1.20:8080/v1")
        val users = request.filter { it.role == MessageRole.USER }
        assertEquals("one user turn, not the reminder's and his", 1, users.size)
        val text = users.single().textOf()
        assertTrue("the reminder rides first", text.indexOf("<time_reminder>") in 0 until text.indexOf("what is on my list today?"))
    }

    @Test
    fun `a cloud model keeps the reminder as its own turn`() {
        val request = requestFor("https://api.openai.com/v1")
        val users = request.filter { it.role == MessageRole.USER }
        assertEquals(2, users.size)
        assertTrue(users.first().textOf().contains("<time_reminder>"))
        assertFalse(users.first().textOf().contains("what is on my list today?"))
    }

    @Test
    fun `merging is for local models only, and a cloud request is the same list`() {
        val turn = applyTimeReminder(listOf(UIMessage.user("hello")))
        assertEquals(2, turn.size)
        assertSame(turn, turn.mergedForRoles(room = false, local = false))
        val merged = turn.mergedForRoles(room = false, local = true)
        assertEquals(1, merged.size)
        assertFalse("his message is in it, so it is not synthetic", merged.single().isSynthetic)
    }

    @Test
    fun `local means the phone's engines or a private address`() {
        assertTrue(ProviderSetting.LlamaCppLocal().runsLocally())
        assertTrue(ProviderSetting.LiteRtLocal().runsLocally())
        assertTrue(ProviderSetting.OpenAI(baseUrl = "http://192.168.1.20:8080/v1").runsLocally())
        assertTrue(ProviderSetting.OpenAI(baseUrl = "http://localhost:11434/v1").runsLocally())
        assertFalse(ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1").runsLocally())
        assertFalse(ProviderSetting.Google().runsLocally())
    }
}

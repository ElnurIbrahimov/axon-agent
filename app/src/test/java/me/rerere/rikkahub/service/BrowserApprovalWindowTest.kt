package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import android.webkit.ValueCallback
import android.webkit.WebView
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.LocalToolSource
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.createBrowserTool
import me.rerere.rikkahub.data.ai.tools.withTurnPresence
import me.rerere.rikkahub.service.chat.REPEATED_FAILURE_DENIAL
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A browser task may run for five minutes from browser_open, and the wait for his answer counted:
 * an Allow after six was refused ("no longer what this call would press"), and the model opened the
 * page, filled the form and asked again. Any answer of his starts the time again, for the chat the
 * page belongs to and never for a run nobody attends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserApprovalWindowTest {

    private var rig: ChatEngineRig? = null
    private var open: WebView? = null
    private val marked = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        marked.forEach(HeadlessConversations::unmark)
        open?.let(BrowserController::unbindForeground)
        BrowserController.clearTaskWindow()
        rig?.close()
    }

    /** A shop's page whose button reads "Place your order". */
    private class Page(context: Context) : WebView(context) {
        /** The scripts that clicked something. */
        val clicks = mutableListOf<String>()
        private val button = buildJsonObject {
            put("labels", buildJsonArray { add("Place your order") })
            put("button", true)
        }

        override fun getUrl(): String = "https://shop.example/cart"
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            if (".click()" in script) clicks += script
            resultCallback?.onReceiveValue(if ("readyState" in script) "\"complete\"" else JsonPrimitive(button.toString()).toString())
        }
    }

    private val order = SensitiveTargets.Target(Kind.PAY, "Place your order", "shop.example")

    private fun waiting(
        id: String = "call-1",
        name: String = "browser_click",
        input: String = """{"selector":"#go","full":true}""",
        target: SensitiveTargets.Target? = order,
        present: Boolean = true,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        approvalState = ToolApprovalState.Pending,
        metadata = withTurnPresence(
            target?.let { buildJsonObject { put(SensitiveTargets.METADATA_KEY, it.toJson()) } },
            present = present,
        ),
    )

    /** A chat that stopped on [calls], with the real browser tools behind it. */
    private fun parkedOn(vararg calls: UIMessagePart.Tool): Uuid {
        val rig = ChatEngineRig().also { rig = it }
        rig.toolSourceOverride = object : LocalToolSource {
            override fun getTools(options: List<LocalToolOption>, invocationContext: ToolInvocationContext): List<Tool> =
                listOf("browser_click", "browser_get_text").mapNotNull { createBrowserTool(it, rig.app, invocationContext) } +
                    Tool(name = "send_note", description = "test tool", needsApproval = { true }, execute = { listOf(UIMessagePart.Text("sent")) })
        }
        rig.provider.script(MODEL_ID, reply("done"))
        return rig.newChat(listOf(UIMessage.user("order it"), UIMessage(role = MessageRole.ASSISTANT, parts = calls.toList())))
    }

    /** The page [owner] opened, longer ago than a task may take. */
    private fun oldPageOf(owner: Uuid): Page = Page(rig!!.app).also {
        open = it
        BrowserController.bindForeground(it)
        BrowserController.claimForeground(owner.toString())
        BrowserController.currentTaskStartedAt = System.currentTimeMillis() - BrowserController.singleTaskTimeoutMs - 60_000
        assertFalse("the task's time is up", BrowserController.isWithinTaskWindow())
    }

    private fun answer(id: Uuid, approved: Boolean, call: String = "call-1", reason: String = "", words: String? = null) {
        val rig = rig!!
        rig.drive { assertTrue(rig.service.answerToolApproval(id, call, approved = approved, reason = reason, answer = words)) }
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == call }.approvalState !is ToolApprovalState.Pending
        }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    private fun result(id: Uuid, call: String = "call-1"): String =
        rig!!.service.getConversationFlow(id).value.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == call }
            .output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }

    @Test
    fun `a press he allows after the time ran out still runs`() {
        val id = parkedOn(waiting())
        val page = oldPageOf(id)

        answer(id, approved = true)

        assertEquals(result(id), 1, page.clicks.size)
        assertTrue("the task has its time again", BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `a read he allows after the time ran out still runs`() {
        val id = parkedOn(waiting(name = "browser_get_text", input = """{"extract_mode":"raw"}""", target = null))
        oldPageOf(id)

        answer(id, approved = true)

        assertTrue("it ran", result(id).isNotEmpty())
        assertFalse(result(id), "browser_task_timeout" in result(id))
    }

    @Test
    fun `the time starts when the last answer is in`() {
        val id = parkedOn(waiting(), waiting(id = "call-2", name = "browser_get_text", input = "{}", target = null))
        val page = oldPageOf(id)

        answer(id, approved = true)
        assertFalse("the turn still waits", BrowserController.isWithinTaskWindow())
        answer(id, approved = false, call = "call-2")

        assertEquals(result(id), 1, page.clicks.size)
    }

    @Test
    fun `a no is an answer too, and presses nothing`() {
        val id = parkedOn(waiting())
        val page = oldPageOf(id)

        answer(id, approved = false)

        assertTrue("the task may go on another way", BrowserController.isWithinTaskWindow())
        assertTrue(page.clicks.isEmpty())
    }

    @Test
    fun `an answer to a question starts the time again`() {
        val id = parkedOn(waiting(name = "ask_user", input = """{"questions":[{"id":"size","question":"Which size?"}]}""", target = null))
        oldPageOf(id)

        answer(id, approved = true, words = "Medium")

        assertTrue(BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `a yes to a call that has nothing to do with the browser starts it too`() {
        val id = parkedOn(waiting(name = "send_note", input = "{}", target = null))
        oldPageOf(id)

        answer(id, approved = true)

        assertEquals("sent", result(id))
        assertTrue(BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `a refusal he did not give starts nothing`() {
        val id = parkedOn(waiting())
        oldPageOf(id)

        // Telegram's own no to a call that keeps failing: a loop must not win itself more time.
        answer(id, approved = false, reason = "$REPEATED_FAILURE_DENIAL: browser_click returned an error 3 times")

        assertFalse(BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `an answer in another chat gives this page no time`() {
        val id = parkedOn(waiting(name = "send_note", input = "{}", target = null))
        oldPageOf(Uuid.random())

        answer(id, approved = true)

        assertFalse(BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `a page another chat has opened since stays that chat's`() {
        val id = parkedOn(waiting(target = null))
        val page = oldPageOf(Uuid.random())

        answer(id, approved = true)

        assertTrue(result(id), "browser_owned_by_another_chat" in result(id))
        assertFalse(BrowserController.isWithinTaskWindow())
        assertTrue(page.clicks.isEmpty())
    }

    @Test
    fun `a page that is gone is still refused`() {
        val id = parkedOn(waiting())
        val page = oldPageOf(id)
        BrowserController.unbindForeground(page)

        answer(id, approved = true)

        assertTrue(result(id), "target_changed" in result(id))
        assertNull("no task without a page", BrowserController.currentTaskStartedAt)
        assertTrue(page.clicks.isEmpty())
    }

    @Test
    fun `a scheduled run gets no more time, nor does the chat it left behind`() {
        val id = parkedOn(waiting())
        val page = oldPageOf(id)
        HeadlessConversations.mark(id)
        marked += id
        answer(id, approved = true)
        assertFalse(BrowserController.isWithinTaskWindow())
        HeadlessConversations.unmark(id)

        val rig = rig!!
        rig.provider.script(MODEL_ID, reply("done"))
        val left = rig.newChat(listOf(UIMessage.user("order it"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(waiting()))))
        rig.drive { rig.service.saveConversation(left, rig.service.getConversationFlow(left).value.copy(title = "[Scheduled] Order")) }
        BrowserController.claimForeground(left.toString())
        answer(left, approved = true)

        assertFalse(BrowserController.isWithinTaskWindow())
        assertTrue(page.clicks.isEmpty())
    }

    @Test
    fun `a turn he was not there for gets no more time`() {
        val id = parkedOn(waiting(present = false))
        val page = oldPageOf(id)

        answer(id, approved = true)

        assertFalse(BrowserController.isWithinTaskWindow())
        assertTrue(page.clicks.isEmpty())
    }
}

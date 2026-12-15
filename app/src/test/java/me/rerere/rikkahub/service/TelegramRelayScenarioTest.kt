package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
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
 * What the Telegram relay sends for a turn it did not drive (a helper's wake-up, an approval's
 * resume, a turn he started in the app), with the real chat engine producing the turns.
 *
 * - A turn that failed before writing anything left the previous reply last, and the relay sent it
 *   again as if it were new.
 * - A question he asked in the app on a group's chat was posted to the group, also when the
 *   answer came after an approval or through a helper's report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramRelayScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun ChatEngineRig.collectTurns(): Pair<CopyOnWriteArrayList<TurnDone>, kotlinx.coroutines.Job> {
        val done = CopyOnWriteArrayList<TurnDone>()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { service.turnDoneFlow.collect { done += it } }
        return done to job
    }

    private fun ChatEngineRig.awaitTurns(done: List<TurnDone>, count: Int) {
        awaitValue(what = { "only ${done.size} of $count turns ended" }) { done.size.takeIf { it >= count } }
    }

    private fun ChatEngineRig.relayed(id: kotlin.uuid.Uuid, done: TurnDone, toOwnerChat: Boolean, optIn: Boolean = false): String? =
        externalReplyToRelay(service.getConversationFlow(id).value, done, toOwnerChat = toOwnerChat, relayAppTurnsToOthers = optIn)

    private fun helperReport(text: String) = UIMessagePart.SubAgentResult(runId = "run-1", label = "helper", status = "COMPLETED", result = text)

    @Test
    fun `a turn that failed before writing anything relays nothing`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("First answer."), fail("HTTP 429: rate limited"))
        val id = rig.newChat()
        val (done, watcher) = rig.collectTurns()
        try {
            // A helper's report wakes the chat (not something he typed).
            rig.drive { rig.service.sendMessage(id, listOf(helperReport("first result"))) }
            rig.awaitIdle(id)
            rig.awaitTurns(done, 1)
            assertEquals("First answer.", rig.relayed(id, done[0], toOwnerChat = true))

            rig.drive { rig.service.sendMessage(id, listOf(helperReport("second result"))) }
            rig.awaitIdle(id)
            rig.awaitTurns(done, 2)
            assertNull("the previous reply is not sent again", rig.relayed(id, done[1], toOwnerChat = true))
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun `a turn he started in the app on a group's chat stays in the app unless he opts in`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Private answer."), reply("What the helper found."))
        val id = rig.newChat()
        val (done, watcher) = rig.collectTurns()
        try {
            rig.send(id, "something private")
            rig.awaitIdle(id)
            rig.awaitTurns(done, 1)
            assertTrue(done[0].startedInApp)
            assertNull("not to the group", rig.relayed(id, done[0], toOwnerChat = false))
            assertEquals("his own chat still gets it", "Private answer.", rig.relayed(id, done[0], toOwnerChat = true))
            assertEquals("he opted in", "Private answer.", rig.relayed(id, done[0], toOwnerChat = false, optIn = true))

            // The helper that private turn sent comes back: its answer is his too.
            rig.drive { rig.service.sendMessage(id, listOf(helperReport("the private details"))) }
            rig.awaitIdle(id)
            rig.awaitTurns(done, 2)
            assertTrue(done[1].startedInApp)
            assertNull("the helper's report of his turn stays in the app", rig.relayed(id, done[1], toOwnerChat = false))
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun `a helper sent by the group's own turn reports back to the group`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("On it."), reply("Report answer."))
        val id = rig.newChat()
        val (done, watcher) = rig.collectTurns()
        try {
            // Someone in the group asked (the Telegram path marks it as not his).
            rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("look this up")), notPresent = true, senderName = "Aysel") }
            rig.awaitIdle(id)
            rig.awaitTurns(done, 1)
            assertFalse(done[0].startedInApp)

            rig.drive { rig.service.sendMessage(id, listOf(helperReport("found it"))) }
            rig.awaitIdle(id)
            rig.awaitTurns(done, 2)
            assertFalse(done[1].startedInApp)
            assertEquals("Report answer.", rig.relayed(id, done[1], toOwnerChat = false))
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun `his app turn that waited for his approval in the app posts nothing to the group`() {
        val note = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = ChatEngineRig(listOf(note)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            GatedScriptedProvider.Step.Reply(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Tool(toolCallId = "call-1", toolName = "send_note", input = """{"n":1}""")),
                ),
            ),
            reply("Private note sent."),
        )
        val id = rig.newChat()
        val (done, watcher) = rig.collectTurns()
        try {
            rig.send(id, "send my private note")
            rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } }
            rig.awaitIdle(id)

            rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
            rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("Private note sent.") == true }
            rig.awaitIdle(id)
            rig.awaitValue(what = { "the resume never reported: $done" }) { done.lastOrNull()?.takeIf { rig.relayed(id, it, toOwnerChat = true) != null } }

            val resumed = done.last()
            assertTrue("the resume carries his app turn's origin", resumed.startedInApp)
            assertNull("nothing to the group", rig.relayed(id, resumed, toOwnerChat = false))
            assertEquals("Private note sent.", rig.relayed(id, resumed, toOwnerChat = false, optIn = true))
        } finally {
            watcher.cancel()
        }
    }
}

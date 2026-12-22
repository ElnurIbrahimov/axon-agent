package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * How long "Allow for this task" lasts for a shell: to the end of the turn, across a wait for his
 * answer, and across all rounds of a long task. And for one host: used, it stays alive; after outside
 * text it is paused. The rules are ToolApprovalAllowListTest's; here the turn itself applies them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnGrantScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val clockBefore = ToolApprovalAllowList.clock
    private val granted = mutableListOf<Uuid>()

    @After
    fun tearDown() {
        ToolApprovalAllowList.clock = clockBefore
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        granted.forEach(ToolApprovalAllowList::clearChat)
        rig?.close()
    }

    private fun grantShell(id: Uuid) {
        granted += id
        ToolApprovalAllowList.grantForChat(id, SHELL)
        assertTrue(ToolApprovalAllowList.hasLiveShellGrant(id))
    }

    private fun ChatEngineRig.awaitWaiting(id: Uuid) {
        awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        awaitIdle(id, timeoutMs = 10_000)
    }

    @Test
    fun `a shell grant ends when the turn is done`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Done."))
        val id = rig.newChat()
        grantShell(id)

        rig.send(id, "tidy up")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertFalse(ToolApprovalAllowList.hasLiveShellGrant(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a shell grant stays while a call waits for him, and ends with the turn after it`() {
        val note = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = ChatEngineRig(listOf(note)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("Sent."))
        val id = rig.newChat()
        grantShell(id)

        rig.send(id, "send it")
        rig.awaitWaiting(id)
        assertTrue("the task is not over: it waits for him", ToolApprovalAllowList.hasLiveShellGrant(id))

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText().endsWith("Sent.") }
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertFalse(ToolApprovalAllowList.hasLiveShellGrant(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a shell grant lasts across the rounds of a long task and ends when the task stops on its own`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val time = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val rig = ChatEngineRig(listOf(time)) { it.copy(enableReflectionRetry = false) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            // The first round runs out of steps and sums up; the second finishes the task.
            toolCall("call-1", "get_time_info", "{}"),
            reply("The time is read, the note is left."),
            reply("All done.", pauseAfterChunk = 1),
        )
        val id = rig.newChat()
        rig.service.startLongTask(id, minutes = 30, capUsd = null)
        rig.awaitValue { rig.service.longTasks.value[id] }
        grantShell(id)

        rig.send(id, "read the time and write the note")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 20_000)
        assertTrue("the second round is the same task", ToolApprovalAllowList.hasLiveShellGrant(id))

        rig.provider.gate(MODEL_ID, 3).release()
        rig.awaitIdle(id, timeoutMs = 20_000)
        assertTrue(rig.persisted(id)!!.currentMessages.last().toText().endsWith("All done."))
        assertFalse("the task is over", ToolApprovalAllowList.hasLiveShellGrant(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- one host ----

    /** The commands that ran, in order. */
    private val runs = CopyOnWriteArrayList<String>()

    /** A shell that asks; [after] runs in each command. The first one waits until his grant is noted. */
    private fun shell(after: () -> Unit = {}) = Tool(
        name = SHELL,
        description = "test tool",
        needsApproval = { true },
        execute = { input ->
            runs += input.toString()
            // His tap resumes the turn and notes the grant side by side.
            withTimeoutOrNull(5_000) { while (granted.none { ToolApprovalAllowList.liveHostGrants(it).isNotEmpty() }) delay(5) }
            after()
            listOf(UIMessagePart.Text("ok"))
        },
    )

    private fun read(call: String, page: String) = toolCall(call, SHELL, """{"command":"curl -s https://$HOST/$page"}""")

    /** Sends [text], and answers the first call's card with "Allow api.example.com for this task". */
    private fun ChatEngineRig.sendAndAllowHost(id: Uuid, text: String) {
        granted += id
        send(id, text)
        awaitWaiting(id)
        drive { service.handleToolApproval(id, "call-1", approved = true, scope = ChatService.ApprovalScope.ChatScope) }
    }

    @Test
    fun `a host he allowed stays allowed while the task uses it`() {
        // Each read takes ten minutes; the grant lasts fifteen after its last use.
        var now = 1_000_000L
        ToolApprovalAllowList.clock = { now }
        val rig = ChatEngineRig(listOf(shell { now += 10 * 60_000L })).also { rig = it }
        rig.provider.script(MODEL_ID, read("call-1", "v1"), read("call-2", "v2"), read("call-3", "v3"), reply("Read all three."))
        val id = rig.newChat()

        rig.sendAndAllowHost(id, "read all three pages")
        rig.awaitState(id, timeoutMs = 20_000) { c ->
            c.currentMessages.last().let { reply -> reply.toText().endsWith("Read all three.") || reply.getTools().any { it.isPending && it.toolCallId != "call-1" } }
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("none of the later reads asked", 3, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `outside text between two reads pauses the host he allowed`() {
        val search = Tool(name = "search_web", description = "test tool", execute = { listOf(UIMessagePart.Text("a page's words")) })
        val rig = ChatEngineRig(listOf(shell(), search)).also { rig = it }
        rig.provider.script(MODEL_ID, read("call-1", "v1"), toolCall("call-2", "search_web", """{"query":"rates"}"""), read("call-3", "v2"), reply("never asked for"))
        val id = rig.newChat()

        rig.sendAndAllowHost(id, "read it, look it up, read it again")
        rig.awaitState(id, timeoutMs = 20_000) { c -> c.currentMessages.last().getTools().any { it.toolCallId == "call-3" && it.isPending } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the second read waits for him", 1, runs.size)
        val grant = ToolApprovalAllowList.hostGrant(id, HOST)
        assertNotNull("the task is not over", grant)
        assertTrue("paused until he allows it again", grant!!.paused)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `allowing one host for the task covers the next read of it, and ends with the turn`() {
        val rig = ChatEngineRig(listOf(shell())).also { rig = it }
        rig.provider.script(MODEL_ID, read("call-1", "v1"), read("call-2", "v2"), reply("Read both."))
        val id = rig.newChat()

        rig.sendAndAllowHost(id, "read both pages")
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText().endsWith("Read both.") }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the second read did not ask", 2, runs.size)
        assertEquals("the grant is over", emptyList<String>(), ToolApprovalAllowList.liveHostGrants(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        const val SHELL = "termux_run_command"
        const val HOST = "api.example.com"
    }
}

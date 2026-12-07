package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A turn the step limit ended used to skip its wrap-up ("what is done, what is left") because the
 * reflection retry was to take over; when the reflection gave no guidance, nothing took over and
 * the reply ended on a tool call. The reflection now runs before the wrap-up decision, once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForcedStopWrapUpScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        rig?.close()
    }

    @Test
    fun `a step-limit stop with no guidance from the reflection gets its wrap-up`() {
        ToolRuntimeLimits.maxToolSteps = 1
        // A read-only tool the approval policy runs unasked.
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val rig = ChatEngineRig(listOf(lookup)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            // The reflection (no fast model set, so the chat model) has nothing to suggest.
            reply("I can't tell from this."),
            reply("Done: read the time. Left: the rest."),
        )
        val id = rig.newChat()

        rig.send(id, "find it")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val last = rig.persisted(id)!!.currentMessages.last()
        assertEquals("the reply: ${last.parts}", "max_steps", last.stopReason)
        assertTrue(
            "the reply ends with its wrap-up: ${last.parts}",
            (last.parts.last() as? UIMessagePart.Text)?.text == "Done: read the time. Left: the rest.",
        )
        assertEquals(
            "the tool step, one reflection, the wrap-up",
            listOf(true, false, true),
            rig.provider.requests.map { it.streamed },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `guidance from the reflection skips the wrap-up and retries, reflecting once`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val rig = ChatEngineRig(listOf(lookup)).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            reply("GUIDANCE: answer from the time you have."),
            reply("It is 12:00."),
        )
        val id = rig.newChat()

        rig.send(id, "what time is it")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "the tool step, one reflection, the retry",
            listOf(true, false, true),
            rig.provider.requests.map { it.streamed },
        )
        assertTrue(
            "the retry answered: ${rig.persisted(id)!!.currentMessages.last().parts}",
            rig.persisted(id)!!.currentMessages.last().toText().endsWith("It is 12:00."),
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room member that hits the step limit still gets its closing words`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val leonie = me.rerere.rikkahub.data.model.Assistant(name = "Leonie")
        val rig = ChatEngineRig(listOf(lookup)) { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val closing = "Done: read the time. Left: the rest."
        // Reflection is on (the default), but rooms do not reflect: the loop's own wrap-up follows.
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}"), reply(closing), *Array(10) { reply("[]") })
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = me.rerere.rikkahub.room.RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(purpose = "plan the trip", kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "@Leonie what time is it there?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == leonie.id && it.toText().endsWith(closing) } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val hers = rig.service.getConversationFlow(id).value.currentMessages.last { it.speakerId == leonie.id }
        assertEquals("the reply: ${hers.parts}", "max_steps", hers.stopReason)
        assertEquals("the reply ends with its wrap-up: ${hers.parts}", closing, (hers.parts.last() as? UIMessagePart.Text)?.text)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

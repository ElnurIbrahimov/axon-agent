package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.withSteers
import me.rerere.rikkahub.data.ai.withSteersExpanded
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

/** E1 - the owner redirects a running task; the next step reads the note, once, at a fixed place. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SteeringTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a stored note splits the reply on the wire and is read once`() {
        val tool = UIMessagePart.Tool(toolCallId = "c1", toolName = "get_time_info", input = "{}", output = listOf(UIMessagePart.Text("12:00")))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Checking."), tool))
            .withSteers(listOf("use the blue one"), nowMs = 1L)
            .let { it.copy(parts = it.parts + UIMessagePart.Text("Blue it is.")) }
        val wire = listOf(UIMessage.user("pick a colour"), reply).withSteersExpanded()

        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT), wire.map { it.role })
        assertTrue(wire[2].toText().contains("use the blue one"))
        assertEquals(2, wire[1].parts.size)
        assertEquals("Blue it is.", wire[3].toText())
        assertEquals(1, wire.count { it.toText().contains("use the blue one") })
    }

    @Test
    fun `a note sent while a tool runs reaches the next step and stays on the reply`() {
        val proceed = CompletableDeferred<Unit>()
        val slowTool = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                proceed.await()
                listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
            },
        )
        val rig = ChatEngineRig(listOf(slowTool)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("c1", "get_time_info", "{}"), reply("Done, blue it is."))
        val id = rig.newChat()

        rig.send(id, "pick a colour")
        rig.awaitState(id) { conv -> conv.currentMessages.lastOrNull()?.getTools()?.isNotEmpty() == true }
        assertTrue(rig.drive { rig.service.steer(id, "use the blue one") })
        proceed.complete(Unit)
        rig.awaitIdle(id)

        val second = rig.provider.requests[1].messages
        val noteAt = second.indexOfFirst { it.role == MessageRole.USER && it.toText().contains("use the blue one") }
        assertTrue("the second request reads the note: ${second.map { it.role to it.toText().take(40) }}", noteAt > 0)
        assertEquals(MessageRole.ASSISTANT, second[noteAt - 1].role)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals(listOf("use the blue one"), saved.annotations.filterIsInstance<UIMessageAnnotation.Steer>().map { it.text })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

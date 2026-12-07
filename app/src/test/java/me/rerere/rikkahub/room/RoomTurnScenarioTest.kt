package me.rerere.rikkahub.room

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Room turns through the real generation loop, with a scripted provider (no network). Each test
 * is one scenario from the rooms test set; the assertions are what the scenario must never break.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomTurnScenarioTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val marianne = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(marianne to "Marianne", rex to "Rex", juno to "Juno")
    private val conversation = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")

    private fun contextFor(speaker: Uuid, history: List<UIMessage>, reason: WakeReason = WakeReason.OPEN_FLOOR) =
        buildRoomPromptContext(
            RoomTurnInputs(
                conversationId = conversation,
                speaker = speaker,
                wake = RoomWake(speaker, isLast = false, reason = reason),
                hostId = marianne,
                members = listOf(marianne, rex, juno),
                names = names,
                ownerName = "Sam",
                sealed = history.mapTo(HashSet()) { it.id },
            )
        )!!

    private fun peer(speaker: Uuid, vararg parts: UIMessagePart) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList(), speakerId = speaker)

    private fun List<UIMessage>.wireText() = joinToString("\n") { message ->
        message.role.name + ": " + message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    }

    // S19: a peer's signed reasoning, tools and signatures never reach another member.
    @Test
    fun `a peer reaches the speaker as a named user turn with nothing of its own inside`() = runBlocking {
        val signed = buildJsonObject { put("thoughtSignature", JsonPrimitive("SIG-REX")) }
        val history = listOf(
            UIMessage.user("Where should we stay in Gabala?"),
            peer(
                marianne,
                UIMessagePart.Reasoning("SECRET-MARIANNE"),
                UIMessagePart.Tool(toolCallId = "c1", toolName = "search_web", input = "{}", output = listOf(UIMessagePart.Text("r"))),
                UIMessagePart.Text("Qafqaz Riviera, by the lake.", metadata = signed),
            ),
        )
        val harness = GenerationLoopHarness(context, listOf(text("Too pricey; try Gabala Garden.")))
        val out = harness.run(history, emptyList(), room = contextFor(rex, history))

        val request = harness.provider.requests.single()
        assertTrue(request.none { it.parts.any { part -> part is UIMessagePart.Reasoning || part is UIMessagePart.Tool } })
        assertTrue(request.flatMap { it.parts }.all { it.metadata == null })
        val wire = request.wireText()
        assertFalse(wire.contains("SECRET-MARIANNE"))
        assertTrue(wire.contains("<msg from=\"Marianne\">\n(Marianne used search web)\nQafqaz Riviera, by the lake."))
        assertTrue(wire.contains("<msg from=\"Sam\">\nWhere should we stay in Gabala?"))
        assertEquals(MessageRole.USER, request.last().role)
        request.zipWithNext().forEach { (a, b) -> assertFalse(a.role == MessageRole.USER && b.role == MessageRole.USER) }
        // Each member keeps its own provider cache key.
        assertEquals("$conversation/$rex", harness.provider.sessionIds.single())

        // The reply is Rex's own new message; Marianne's message is untouched.
        assertEquals(3, out.size)
        assertEquals(rex, out.last().speakerId)
        assertEquals("Too pricey; try Gabala Garden.", out.last().toText())
        assertEquals(history[1], out[1])
    }

    // S17: a member that starts writing as someone else is cut there.
    @Test
    fun `a streamed reply that turns into another speaker's line is cut`() = runBlocking {
        val history = listOf(UIMessage.user("When do we leave?"))
        val harness = GenerationLoopHarness(
            context,
            listOf(text("[Juno] Friday 9am works.\nSam: great, book it")),
            stream = true,
        )
        val out = harness.run(history, emptyList(), room = contextFor(juno, history, WakeReason.MENTIONED))
        assertEquals("Friday 9am works.\n", out.last().toText())
        assertEquals(juno, out.last().speakerId)
    }

    // The second speaker in a round gets its own bubble (the old runner merged it into the first).
    @Test
    fun `a member answering right after a peer gets its own message`() = runBlocking {
        val history = listOf(UIMessage.user("Hotels?"), peer(marianne, UIMessagePart.Text("Riviera.")))
        val harness = GenerationLoopHarness(context, listOf(text("Agreed.")), stream = true)
        val out = harness.run(history, emptyList(), room = contextFor(juno, history))
        assertEquals(3, out.size)
        assertEquals("Riviera.", out[1].toText())
        assertEquals(juno, out[2].speakerId)
    }

    // Staying quiet: the call runs, and the member's turn ends there with no second request.
    @Test
    fun `room_pass ends the member's turn after one request`() = runBlocking {
        val history = listOf(UIMessage.user("Hotels?"), peer(marianne, UIMessagePart.Text("Riviera.")))
        val harness = GenerationLoopHarness(
            context,
            listOf(GenerationLoopHarness.toolCall("p1", ROOM_PASS_TOOL, """{"react":"👍"}""")),
            stream = true,
        )
        val out = harness.run(history, listOf(roomPassTool()), room = contextFor(juno, history))

        assertEquals("no request after the call", 1, harness.provider.requests.size)
        val offered = harness.provider.toolNames.single()
        assertTrue(offered.toString(), ROOM_PASS_TOOL in offered)
        assertFalse("staying quiet alone is no work to plan", "update_plan" in offered)
        val call = out.last().parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertTrue("it ran, so nothing waits on it", call.isExecuted)
        assertEquals(juno, out.last().speakerId)
        assertEquals(null, out.last().stopReason)
        assertEquals(RoomPass.Call("👍"), RoomPass.call(listOf(out.last())))
    }

    // Any other tool still gets the step that reads its result.
    @Test
    fun `a member's other tools still get their answer step`() = runBlocking {
        val history = listOf(UIMessage.user("What time is it there?"))
        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(
            context,
            listOf(GenerationLoopHarness.toolCall("c1", "get_time_info", "{}"), text("Nearly noon.")),
            stream = true,
        )
        val tools = listOf(GenerationLoopHarness.recordingTool("get_time_info", calls = calls), roomPassTool())
        val out = harness.run(history, tools, room = contextFor(juno, history))

        assertEquals(2, harness.provider.requests.size)
        assertEquals(1, calls.size)
        // The answer follows the tool step in the same reply.
        assertTrue(out.last().toText(), out.last().toText().endsWith("Nearly noon."))
        val offered = harness.provider.toolNames.first()
        assertTrue(offered.toString(), offered.containsAll(listOf(ROOM_PASS_TOOL, "update_plan")))
    }

    // S23: a 1:1 turn is exactly what it was before rooms.
    @Test
    fun `a one-to-one turn has no room shape at all`() = runBlocking {
        val history = listOf(UIMessage.user("hi"))
        val harness = GenerationLoopHarness(context, listOf(text("Rex: hello")), stream = true)
        val out = harness.run(history, emptyList())
        val request = harness.provider.requests.single()
        assertFalse(request.wireText().contains("<msg from="))
        assertEquals("Rex: hello", out.last().toText())
        assertTrue(harness.provider.sessionIds.single()?.contains('/') != true)
    }
}

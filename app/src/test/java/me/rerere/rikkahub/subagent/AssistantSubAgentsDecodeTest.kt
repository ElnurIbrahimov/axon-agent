package me.rerere.rikkahub.subagent

import android.app.Application
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.datastore.decodeListTolerant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Assistants are stored as one JSON list and the store drops an assistant that does not decode.
 * A roster entry that does not decode must cost only that entry: never the assistant, never its
 * other sub-agents. Robolectric because the skip is logged with android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantSubAgentsDecodeTest {

    private val assistantId = Uuid.parse("0f6b2c1e-3a4d-4e5f-8a9b-1c2d3e4f5a6b")
    private val first = SubAgentProfile(id = Uuid.parse("11111111-2222-4333-8444-555555555555"), name = "Scout", readsWeb = true)
    private val second = SubAgentProfile(id = Uuid.parse("66666666-7777-4888-9999-aaaaaaaaaaaa"), name = "Critic", memory = "shared")

    private fun assistantJson(subAgents: kotlinx.serialization.json.JsonElement?): String {
        val base = JsonInstant.parseToJsonElement(
            JsonInstant.encodeToString(Assistant(id = assistantId, name = "Main")),
        ).jsonObject.toMutableMap()
        if (subAgents == null) base.remove("subAgents") else base["subAgents"] = subAgents
        return JsonObject(base).toString()
    }

    private fun encoded(profile: SubAgentProfile) =
        JsonInstant.parseToJsonElement(JsonInstant.encodeToString(SubAgentProfile.serializer(), profile))

    /** The settings store's real path: the assistants list, decoded entry by entry. */
    private fun decodeStored(vararg assistants: String): Pair<List<Assistant>, Boolean> {
        var droppedAnAssistant = false
        val decoded = decodeListTolerant("[${assistants.joinToString(",")}]", Assistant.serializer(), "assistants") { _, _ ->
            droppedAnAssistant = true
        }
        return decoded to droppedAnAssistant
    }

    @Test
    fun `an assistant saved before rosters existed decodes unchanged`() {
        val (decoded, dropped) = decodeStored(assistantJson(subAgents = null))

        assertFalse(dropped)
        assertEquals(Assistant(id = assistantId, name = "Main"), decoded.single())
        assertTrue(decoded.single().subAgents.isEmpty())
    }

    @Test
    fun `one bad roster entry keeps the assistant and the other entries`() {
        val badUuid = JsonObject(mapOf("id" to JsonPrimitive("not-a-uuid"), "name" to JsonPrimitive("Broken")))
        val wrongType = JsonObject(mapOf("name" to JsonPrimitive("Typed"), "maxTrips" to JsonPrimitive("many")))
        val roster = JsonArray(listOf(encoded(first), badUuid, wrongType, encoded(second)))

        val (decoded, dropped) = decodeStored(assistantJson(roster))

        assertFalse("the assistant itself must survive", dropped)
        val assistant = decoded.single()
        assertEquals(assistantId, assistant.id)
        assertEquals(listOf(first, second), assistant.subAgents)
    }

    @Test
    fun `a bad roster never costs the other assistants either`() {
        val other = JsonInstant.encodeToString(Assistant(id = Uuid.random(), name = "Other"))
        val roster = JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("??")))))

        val (decoded, dropped) = decodeStored(assistantJson(roster), other)

        assertFalse(dropped)
        assertEquals(listOf("Main", "Other"), decoded.map { it.name })
        assertTrue(decoded.first().subAgents.isEmpty())
    }

    @Test
    fun `a roster that is not a list reads as empty and keeps the assistant`() {
        listOf(JsonObject(mapOf("oops" to JsonPrimitive(1))), JsonPrimitive("Scout"), JsonNull).forEach { notAList ->
            val (decoded, dropped) = decodeStored(assistantJson(notAList))

            assertFalse("$notAList dropped the assistant", dropped)
            assertEquals(assistantId, decoded.single().id)
            assertTrue(decoded.single().subAgents.isEmpty())
        }
    }

    @Test
    fun `a profile saved before this batch decodes with every new field at its default`() {
        val id = Uuid.parse("abcdefab-cdef-4abc-8def-abcdefabcdef")
        val old = """{"id":"$id","name":"Researcher","description":"Digs","systemPrompt":"Be brief","modelId":null,"enabled":false}"""

        val standalone = JsonInstant.decodeFromString(SubAgentProfile.serializer(), old)
        val inRoster = decodeStored(assistantJson(JsonInstant.parseToJsonElement("[$old]"))).first.single().subAgents.single()

        val expected = SubAgentProfile(
            id = id, name = "Researcher", description = "Digs", systemPrompt = "Be brief", modelId = null, enabled = false,
        )
        assertEquals(expected, standalone)
        assertEquals(expected, inRoster)
        assertEquals(null, inRoster.linkedAssistantId)
        assertEquals(null, inRoster.tools)
        assertFalse(inRoster.readsWeb)
        assertEquals("none", inRoster.memory)
        assertTrue(inRoster.autoDelegate)
        assertTrue(inRoster.lessons.isEmpty())
    }

    @Test
    fun `encoding is the plain list and round-trips`() {
        val roster = listOf(first, second)
        val lenient = JsonInstant.encodeToString(LenientSubAgentListSerializer, roster)

        assertEquals(JsonInstant.encodeToString(ListSerializer(SubAgentProfile.serializer()), roster), lenient)
        assertEquals(roster, JsonInstant.decodeFromString(LenientSubAgentListSerializer, lenient))
        val assistant = Assistant(id = assistantId, name = "Main", subAgents = roster)
        assertEquals(assistant, JsonInstant.decodeFromString(Assistant.serializer(), JsonInstant.encodeToString(assistant)))
    }

    @Test
    fun `a crew lead's linked seats and its member round-trip through the stored list`() {
        // B7a: after the crew step every seat names the assistant it runs as; the member wears the reserved tag.
        val member = Assistant(
            id = me.rerere.rikkahub.data.model.CrewIds.member(assistantId.toString(), first.id),
            name = "Scout",
            tags = listOf(me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID),
        )
        val seats = listOf(first.copy(linkedAssistantId = member.id), second.copy(linkedAssistantId = member.id, memory = "shared"))
        val lead = Assistant(id = assistantId, name = "Main", subAgents = seats)

        val (decoded, dropped) = decodeStored(JsonInstant.encodeToString(lead), JsonInstant.encodeToString(member))

        assertFalse(dropped)
        assertEquals(listOf(lead, member), decoded)
        assertEquals(listOf(member.id, member.id), decoded.first().subAgents.map { it.linkedAssistantId })
    }

    @Test
    fun `the pure reader counts what it skipped`() {
        val roster = JsonArray(listOf(encoded(first), JsonPrimitive(42), encoded(second)))

        val result = decodeRosterLeniently(JsonInstant, roster)

        assertEquals(listOf(first, second), result.kept)
        assertEquals(1, result.dropped)
        assertTrue(result.firstError != null)
        assertEquals(0, decodeRosterLeniently(JsonInstant, JsonNull).dropped)
    }
}

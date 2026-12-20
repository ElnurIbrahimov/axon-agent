package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B9 (B7 review deferrals): a crew member is a copy of its lead, so the lead's model (for a seat with
 * none of its own) was frozen in it, and a model he switched on the lead left the helpers on the old
 * one. It follows the lead now, unless the seat has a model of its own. Request headers are not copied
 * at all (B9b fix round 4): a lead's reach its members at request time ([requestHeadersOf]), so a
 * lead's header edit changes no member.
 */
class CrewFollowsLeadTest {

    private val oldModel = Uuid.random()
    private val newModel = Uuid.random()
    private val ownModel = Uuid.random()

    /** His own proxy (the lead's models) and a cloud provider (Atlas's). */
    private val proxy = ProviderSetting.OpenAI(
        name = "Home proxy",
        models = listOf(Model(modelId = "old", id = oldModel), Model(modelId = "new", id = newModel)),
    )
    private val cloud = ProviderSetting.OpenAI(name = "Cloud", models = listOf(Model(modelId = "own", id = ownModel)))

    private fun member(name: String, headers: List<CustomHeader>, model: Uuid?) = Assistant(
        name = name,
        tags = listOf(CREW_MEMBERS_TAG_ID),
        customHeaders = headers,
        chatModelId = model,
    )

    /** Made with no model of its own: on the lead's model. */
    private val scout = member("Scout", listOf(CustomHeader("X-Team", "red")), oldModel)

    /** On another provider with a header of its own. */
    private val atlas = member("Atlas", listOf(CustomHeader("X-Proxy-Key", "his-own-key")), ownModel)

    /** A seat whose own model happens to be the lead's. */
    private val planner = member("Planner", emptyList(), oldModel)

    private val lead = Assistant(
        name = "Lead",
        customHeaders = listOf(CustomHeader("X-Proxy-Key", "old-key"), CustomHeader("X-Trace", "on")),
        chatModelId = oldModel,
        subAgents = listOf(
            SubAgentProfile(name = "Scout", linkedAssistantId = scout.id),
            SubAgentProfile(name = "Atlas", linkedAssistantId = atlas.id, modelId = ownModel),
            SubAgentProfile(name = "Planner", linkedAssistantId = planner.id, modelId = oldModel),
        ),
    )
    private val otherCrewMember = member("Elsewhere", emptyList(), oldModel)

    private fun settingsOf(vararg assistants: Assistant) = Settings(providers = listOf(proxy, cloud), assistants = assistants.toList())

    @Test
    fun `a key rotated on the lead changes no member, which holds no copy of it`() {
        val rotated = lead.copy(customHeaders = listOf(CustomHeader("X-Proxy-Key", "new-key"), CustomHeader("X-Region", "eu")))
        val all = listOf(rotated, scout, atlas, otherCrewMember)

        assertSame(all, withCrewFollowingLead(lead, rotated, all))
    }

    @Test
    fun `a member that ran on the lead's model follows a model change, one with a model of its own stays`() {
        val moved = lead.copy(chatModelId = newModel)
        val all = listOf(moved, scout, atlas, planner, otherCrewMember)

        val after = withCrewFollowingLead(lead, moved, all)

        assertEquals(newModel, after.first { it.id == scout.id }.chatModelId)
        assertEquals("its headers stay its own", scout.customHeaders, after.first { it.id == scout.id }.customHeaders)
        assertEquals(ownModel, after.first { it.id == atlas.id }.chatModelId)
        assertEquals("its seat chose the lead's old model itself", oldModel, after.first { it.id == planner.id }.chatModelId)
        assertEquals("not this lead's member", otherCrewMember, after.first { it.id == otherCrewMember.id })
    }

    @Test
    fun `switching the lead's model in the app or from Telegram moves its crew with it`() {
        val settings = settingsOf(lead, scout, atlas)

        val after = settings.withAssistantModel(lead.id, newModel)

        assertEquals(newModel, after.assistants.first { it.id == lead.id }.chatModelId)
        assertEquals(newModel, after.assistants.first { it.id == scout.id }.chatModelId)
        assertEquals(ownModel, after.assistants.first { it.id == atlas.id }.chatModelId)
    }

    @Test
    fun `moving a member in the app or from Telegram changes its model only`() {
        val after = settingsOf(lead, scout).withAssistantModel(scout.id, ownModel)

        val moved = after.assistants.single { it.id == scout.id }
        assertEquals(ownModel, moved.chatModelId)
        assertEquals("its own headers stay; it never held the lead's", scout.customHeaders, moved.customHeaders)
        assertEquals(lead, after.assistants.single { it.id == lead.id })
    }

    @Test
    fun `an edit that touches no model, or a member's own edit, changes nobody else`() {
        val all = listOf(lead, scout, atlas)
        assertSame(all, withCrewFollowingLead(lead, lead.copy(name = "Renamed lead"), all))
        assertSame(all, withCrewFollowingLead(scout, scout.copy(chatModelId = ownModel), all))
    }
}

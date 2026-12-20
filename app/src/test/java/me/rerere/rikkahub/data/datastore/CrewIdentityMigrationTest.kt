package me.rerere.rikkahub.data.datastore

import kotlin.uuid.Uuid
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_NAME
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.data.model.requestHeadersOf
import me.rerere.rikkahub.subagent.SubAgentChildPlan
import me.rerere.rikkahub.subagent.SubAgentOverlay
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.TeammateLook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7a, MIG-1..3: every sub-agent becomes a seat run by a crew member, a clone of its lead in the
 * hidden group; the shared library becomes seats on every lead with Sub-agents on; the migration is
 * idempotent with derived ids; and a dispatch plans the same child before and after.
 */
class CrewIdentityMigrationTest {

    private val leadModel = Model(id = Uuid.parse("10000000-0000-4000-8000-000000000001"), modelId = "lead-model", displayName = "Lead", type = ModelType.CHAT)
    private val scoutModel = Model(id = Uuid.parse("10000000-0000-4000-8000-000000000002"), modelId = "scout-model", displayName = "Scout model", type = ModelType.CHAT)
    private val providers = listOf(ProviderSetting.OpenAI(name = "P", enabled = true, models = listOf(leadModel, scoutModel)))

    private val otherTag = Tag(Uuid.parse("20000000-0000-4000-8000-000000000001"), "Work")
    private val mcp = Uuid.parse("30000000-0000-4000-8000-000000000001")

    private val scout = SubAgentProfile(
        id = Uuid.parse("40000000-0000-4000-8000-000000000001"),
        name = "Scout",
        description = "Finds sources on the web. ".repeat(8),
        systemPrompt = "You are Scout, a careful researcher.",
        modelId = scoutModel.id,
        avatar = "🔭",
        accent = "ember",
        look = TeammateLook(form = "ring", finish = "glaze", variant = 2),
        tools = listOf("search_web"),
        readsWeb = true,
        memory = "own",
        maxTrips = 12,
        timeoutSeconds = 300,
        maxTokensPerRun = 40_000,
        autoDelegate = false,
        lessons = listOf("Prefer primary sources"),
    )
    private val critic = SubAgentProfile(
        id = Uuid.parse("40000000-0000-4000-8000-000000000002"),
        name = "Critic",
        systemPrompt = "",
        memory = "shared",
    )

    private val lead = Assistant(
        id = Uuid.parse("50000000-0000-4000-8000-000000000001"),
        name = "Axon",
        chatModelId = leadModel.id,
        avatar = Avatar.Image("file:///axon-face.png"),
        background = "file:///axon-background.jpg",
        systemPrompt = "You are Axon.",
        roomRole = "leads the work",
        roomVoice = "brisk",
        tags = listOf(otherTag.id),
        temperature = 0.4f,
        topP = 0.9f,
        reasoningLevel = ReasoningLevel.HIGH,
        maxTokens = 2_000,
        enableMemory = true,
        useGlobalMemory = true,
        enableRecentChatsReference = true,
        customHeaders = listOf(CustomHeader("X-Api-Key", "live-key")),
        mcpServers = setOf(mcp),
        localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.SubAgents, LocalToolOption.Clipboard),
        enableWebSearch = true,
        enabledSkills = setOf("agent-core"),
        subAgentModelId = scoutModel.id,
        subAgentSystemPrompt = "Be brief.",
        maxConcurrentSubAgents = 5,
        subAgents = listOf(scout, critic),
    )

    private fun settings(vararg assistants: Assistant, library: List<SubAgentProfile> = emptyList(), tags: List<Tag> = listOf(otherTag)) =
        Settings(assistants = assistants.toList(), subAgents = library, assistantTags = tags, providers = providers)

    private fun Settings.byId(id: Uuid?) = assistants.single { it.id == id }

    // ---- MIG-1: the field-by-field table ----

    @Test
    fun `a seat's crew member is its lead with the seat's persona, model and face`() {
        val migrated = CrewIdentityMigration.apply(settings(lead))
        val seat = migrated.byId(lead.id).subAgents.first()
        val memberId = CrewIds.member(lead.id.toString(), scout.id)
        assertEquals(memberId, seat.linkedAssistantId)
        val member = migrated.byId(memberId)

        assertEquals("Scout", member.name)
        assertEquals("the persona, without the lessons", scout.systemPrompt, member.systemPrompt)
        assertEquals(scoutModel.id, member.chatModelId)
        assertEquals(Avatar.Emoji("🔭"), member.avatar)
        assertEquals(scout.look, member.look)
        assertNull("no managed file of the lead's: deleting the member would delete it", member.background)
        assertEquals("ember", member.accent)
        assertEquals(scout.description.take(120), member.roomRole)
        assertEquals("", member.roomVoice)
        assertEquals(listOf(CREW_MEMBERS_TAG_ID), member.tags)
        assertFalse(member.enableMemory || member.useGlobalMemory || member.enableRecentChatsReference)
        assertTrue(member.subAgents.isEmpty())
        assertNull(member.subAgentModelId)
        assertEquals("", member.subAgentSystemPrompt)
        assertEquals(Assistant().maxConcurrentSubAgents, member.maxConcurrentSubAgents)
        assertEquals(listOf(LocalToolOption.TimeInfo, LocalToolOption.Clipboard), member.localTools)
        assertEquals("none of the lead's request headers: they reach it at request time", emptyList<CustomHeader>(), member.customHeaders)
        // Everything else is the lead's, as the child ran as the lead.
        val listed = member.copy(
            id = lead.id, name = lead.name, systemPrompt = lead.systemPrompt, chatModelId = lead.chatModelId, customHeaders = lead.customHeaders,
            avatar = lead.avatar, background = lead.background, look = lead.look, accent = lead.accent, roomRole = lead.roomRole, roomVoice = lead.roomVoice,
            tags = lead.tags, enableMemory = lead.enableMemory, useGlobalMemory = lead.useGlobalMemory,
            enableRecentChatsReference = lead.enableRecentChatsReference, subAgents = lead.subAgents,
            subAgentModelId = lead.subAgentModelId, subAgentSystemPrompt = lead.subAgentSystemPrompt,
            maxConcurrentSubAgents = lead.maxConcurrentSubAgents, localTools = lead.localTools,
        )
        assertEquals(lead, listed)
    }

    @Test
    fun `the seat keeps its own fields and lessons, and its memory reads as before`() {
        val migrated = CrewIdentityMigration.apply(settings(lead))
        val (scoutSeat, criticSeat) = migrated.byId(lead.id).subAgents
        assertEquals(
            "everything but the link and the memory word is as it was",
            scout.copy(linkedAssistantId = scoutSeat.linkedAssistantId, memory = "none"),
            scoutSeat,
        )
        assertEquals("own on an unlinked seat meant no memory", "none", scoutSeat.memory)
        assertEquals("shared still runs in the lead's memory", "shared", criticSeat.memory)
        assertEquals(listOf("Prefer primary sources"), scoutSeat.lessons)
        assertEquals("the seat's model stays an override", scoutModel.id, scoutSeat.modelId)
        assertEquals("none", CrewIdentityMigration.mapMemory("NONE"))
        assertEquals("none", CrewIdentityMigration.mapMemory("everything"))
        assertEquals("shared", CrewIdentityMigration.mapMemory(" Shared "))
    }

    @Test
    fun `a picture stays the seat's own, no model means the lead's, a blank persona stays blank`() {
        // A member shares no managed file: deleting it, or changing its face, deletes its picture,
        // and that was the seat's face (and every other member's made from it).
        val pictured = scout.copy(image = "file:///scout.png", modelId = null, systemPrompt = "")
        val migrated = CrewIdentityMigration.apply(settings(lead.copy(subAgents = listOf(pictured))))
        val seat = migrated.byId(lead.id).subAgents.single()
        val member = migrated.byId(seat.linkedAssistantId)
        assertEquals("the seat's emoji, not its picture", Avatar.Emoji("🔭"), member.avatar)
        assertEquals("file:///scout.png", seat.image)
        assertEquals(leadModel.id, member.chatModelId)
        assertEquals("", member.systemPrompt)
        val pictureOnly = CrewIdentityMigration.apply(settings(lead.copy(subAgents = listOf(pictured.copy(avatar = null)))))
        assertEquals(Avatar.Dummy, pictureOnly.byId(pictureOnly.byId(lead.id).subAgents.single().linkedAssistantId).avatar)
        val faceless = CrewIdentityMigration.apply(settings(lead.copy(subAgents = listOf(critic))))
        assertEquals(Avatar.Dummy, faceless.byId(faceless.byId(lead.id).subAgents.single().linkedAssistantId).avatar)
    }

    @Test
    fun `linked and dangling seats are left alone and get no member`() {
        val mine = Assistant(id = Uuid.parse("50000000-0000-4000-8000-000000000002"), name = "Mine")
        val linked = scout.copy(linkedAssistantId = mine.id, memory = "own")
        val dangling = critic.copy(linkedAssistantId = Uuid.parse("50000000-0000-4000-8000-0000000000ff"))
        val before = settings(lead.copy(subAgents = listOf(linked, dangling)), mine)

        val migrated = CrewIdentityMigration.apply(before)

        assertSame("nothing to do", before, migrated)
        assertFalse("his own assistant is not moved into the hidden group", migrated.byId(mine.id).isCrewMember())
    }

    @Test
    fun `the library becomes a seat on every lead with Sub-agents on, shadowed by name as today`() {
        val shared = SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000003"), name = "Writer", systemPrompt = "You write.")
        val shadowing = SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000004"), name = "  WRITER ")
        val second = lead.copy(id = Uuid.parse("50000000-0000-4000-8000-000000000003"), name = "Second", subAgents = emptyList())
        val shadowed = lead.copy(id = Uuid.parse("50000000-0000-4000-8000-000000000004"), name = "Shadowed", subAgents = listOf(shadowing))
        val off = lead.copy(id = Uuid.parse("50000000-0000-4000-8000-000000000005"), name = "Off", subAgents = emptyList(), localTools = listOf(LocalToolOption.TimeInfo))
        val holds = lead.copy(id = Uuid.parse("50000000-0000-4000-8000-000000000006"), name = "Holds", subAgents = listOf(shared.copy(linkedAssistantId = Uuid.random())))

        val migrated = CrewIdentityMigration.apply(settings(lead, second, shadowed, off, holds, library = listOf(shared)))

        assertTrue("the library is gone", migrated.subAgents.isEmpty())
        for (taker in listOf(lead, second)) {
            val seat = migrated.byId(taker.id).subAgents.single { it.id == shared.id }
            assertEquals("its member is cloned from this lead", CrewIds.member(taker.id.toString(), shared.id), seat.linkedAssistantId)
            assertEquals("You write.", migrated.byId(seat.linkedAssistantId).systemPrompt)
        }
        assertEquals("the roster's own Writer shadows it", listOf(shadowing.id), migrated.byId(shadowed.id).subAgents.map { it.id })
        assertTrue("no Sub-agents, no seat", migrated.byId(off.id).subAgents.isEmpty())
        assertEquals("a roster holding its id keeps one", 1, migrated.byId(holds.id).subAgents.count { it.id == shared.id })
        assertNotEquals(
            "one seat id on each roster, one member per lead",
            migrated.byId(lead.id).subAgents.single { it.id == shared.id }.linkedAssistantId,
            migrated.byId(second.id).subAgents.single { it.id == shared.id }.linkedAssistantId,
        )
    }

    @Test
    fun `a library entry no lead takes becomes a member of its own`() {
        val shared = SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000005"), name = "Archivist", systemPrompt = "You file things.")
        val plain = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Default", localTools = listOf(LocalToolOption.TimeInfo), temperature = 0.2f)

        val migrated = CrewIdentityMigration.apply(settings(plain, library = listOf(shared)))

        val orphan = migrated.byId(CrewIds.member(CrewIdentityMigration.LIBRARY_KEY, shared.id))
        assertTrue(orphan.isCrewMember())
        assertEquals("You file things.", orphan.systemPrompt)
        assertEquals("built on the default assistant", 0.2f, orphan.temperature)
        assertTrue("no seat anywhere", migrated.assistants.all { it.subAgents.isEmpty() })
        assertTrue(migrated.subAgents.isEmpty())
    }

    @Test
    fun `the reserved tag is added once`() {
        val migrated = CrewIdentityMigration.apply(settings(lead))
        assertEquals(listOf(otherTag, Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)), migrated.assistantTags)
        val renamed = migrated.copy(assistantTags = listOf(Tag(CREW_MEMBERS_TAG_ID, "My crew")))
        assertSame("a renamed tag stays as he named it", renamed, CrewIdentityMigration.apply(renamed))
        val untagged = CrewIdentityMigration.apply(migrated.copy(assistantTags = emptyList()))
        assertEquals(listOf(Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)), untagged.assistantTags)
        assertEquals("no crew, no tag", listOf(otherTag), CrewIdentityMigration.apply(settings(lead.copy(subAgents = emptyList()))).assistantTags)
    }

    @Test
    fun `the placeholder settings are never touched`() {
        val dummy = Settings.dummy().copy(subAgents = listOf(scout))
        assertSame(dummy, CrewIdentityMigration.apply(dummy))
    }

    // ---- MIG-2: idempotence and derived ids ----

    @Test
    fun `a member copies none of its lead's headers, whatever provider it runs on`() {
        // B9b fix round 4: the lead's headers are his proxy's key. A copy would go wherever the
        // member's model later moves; they reach it at request time instead, on the lead's provider only.
        val elsewhereModel = Model(id = Uuid.parse("10000000-0000-4000-8000-000000000003"), modelId = "elsewhere-model", displayName = "Elsewhere", type = ModelType.CHAT)
        val elsewhere = ProviderSetting.OpenAI(name = "Elsewhere", enabled = true, models = listOf(elsewhereModel))
        val courier = SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000003"), name = "Courier", modelId = elsewhereModel.id)
        val before = Settings(
            assistants = listOf(lead.copy(subAgents = listOf(scout, critic, courier))),
            assistantTags = listOf(otherTag),
            providers = providers + elsewhere,
        )

        val migrated = CrewIdentityMigration.apply(before)

        fun memberOf(seat: SubAgentProfile) = migrated.byId(CrewIds.member(lead.id.toString(), seat.id))
        assertEquals("another provider", emptyList<CustomHeader>(), memberOf(courier).customHeaders)
        assertEquals("the lead's provider", emptyList<CustomHeader>(), memberOf(scout).customHeaders)
        assertEquals("no model of its own", emptyList<CustomHeader>(), memberOf(critic).customHeaders)
        assertSame("still a single pass", migrated, CrewIdentityMigration.apply(migrated))
    }

    @Test
    fun `a second pass changes nothing, and an old backup lands on the same members`() {
        val old = settings(lead, library = listOf(SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000006"), name = "Writer")))
        val once = CrewIdentityMigration.apply(old)

        assertSame(once, CrewIdentityMigration.apply(once))
        assertEquals(once, CrewIdentityMigration.apply(CrewIdentityMigration.apply(old)))
        assertEquals("derived, not random", once, CrewIdentityMigration.apply(old))
        val memberIds = once.assistants.filter { it.isCrewMember() }.map { it.id }
        assertEquals(3, memberIds.size)
        assertTrue("fresh ids: never a profile id", memberIds.none { it == scout.id || it == critic.id })
    }

    @Test
    fun `a member he edited is never overwritten when the old roster comes back`() {
        val once = CrewIdentityMigration.apply(settings(lead))
        val memberId = CrewIds.member(lead.id.toString(), scout.id)
        val edited = once.copy(assistants = once.assistants.map { if (it.id == memberId) it.copy(name = "Scout II") else it })
        // The old unlinked roster again (an old backup's roster), beside his edited member.
        val restored = edited.copy(assistants = edited.assistants.map { if (it.id == lead.id) lead else it })

        val migrated = CrewIdentityMigration.apply(restored)

        assertEquals("Scout II", migrated.byId(memberId).name)
        assertEquals(1, migrated.assistants.count { it.id == memberId })
        assertEquals(memberId, migrated.byId(lead.id).subAgents.first().linkedAssistantId)
    }

    // ---- MIG-3: the same child before and after ----

    // Before the migration a library agent was reached after the lead's own roster (no name is
    // shadowed here); after it, the library is empty and the agent is a seat (B7b: the planner no
    // longer reads a library).
    private fun plan(request: SubAgentRequest, s: Settings, leadId: Uuid = lead.id): SubAgentChildPlan =
        (SubAgentOverlay.plan(request, s.byId(leadId).let { it.copy(subAgents = it.subAgents + s.subAgents) }, s.assistants, s.providers) as SubAgentOverlay.Result.Ok).plan

    /** What the run gets: persona, model, memory, tools, web grant and limits. */
    private fun observable(plan: SubAgentChildPlan, s: Settings) = listOf(
        plan.systemPrompt,
        plan.chatModelId ?: s.byId(plan.childAssistantId).chatModelId,
        plan.memoryEnabled,
        plan.tools,
        plan.readsWeb,
        plan.maxTrips,
        plan.timeoutSeconds,
        plan.maxTokensPerRun,
    )

    /** What the child's tools and requests come from. */
    private fun toolSide(a: Assistant) = listOf(
        a.localTools.filterNot { it == LocalToolOption.SubAgents }, a.mcpServers, a.enableWebSearch, a.toolSearchEnabled,
        a.workspaceId, a.enabledSkills, a.modeInjectionIds, a.lorebookIds, a.customBodies,
        a.temperature, a.topP, a.reasoningLevel, a.maxTokens, a.contextMessageLimit, a.fallbackModelIds,
    )

    /** The headers the run's requests carry ([requestHeadersOf]): a member holds none, its lead's come by reference. */
    private fun requestHeaders(plan: SubAgentChildPlan, s: Settings): List<CustomHeader> {
        val runsAs = s.byId(plan.childAssistantId)
        val model = s.findModelById(plan.chatModelId ?: runsAs.chatModelId ?: s.chatModelId)!!
        return s.requestHeadersOf(runsAs, model.findProvider(s.providers)!!.id, delegated = true)
    }

    @Test
    fun `none, own and shared seats, a null model and a request override plan the same child`() {
        val modelless = scout.copy(id = Uuid.parse("40000000-0000-4000-8000-000000000007"), name = "Plain", modelId = null, memory = "none", tools = null, readsWeb = false)
        val library = SubAgentProfile(id = Uuid.parse("40000000-0000-4000-8000-000000000008"), name = "Writer", systemPrompt = "You write.", lessons = listOf("Short"))
        val before = settings(lead.copy(subAgents = listOf(scout, critic, modelless)), library = listOf(library))
        val after = CrewIdentityMigration.apply(before)
        val requests = listOf("Scout", "Critic", "Plain", "Writer").flatMap { name ->
            listOf(
                SubAgentRequest(task = "t", agentName = name),
                SubAgentRequest(task = "t", agentName = name, modelId = leadModel.id.toString(), tools = listOf("search_web")),
            )
        }
        for (request in requests) {
            val was = plan(request, before)
            val now = plan(request, after)
            assertEquals("${request.agentName} ${request.modelId}", observable(was, before), observable(now, after))
            assertEquals(was.agentId, now.agentId)
            assertEquals(toolSide(before.byId(was.childAssistantId)), toolSide(after.byId(now.childAssistantId)))
            assertEquals("${request.agentName} ${request.modelId}", requestHeaders(was, before), requestHeaders(now, after))
        }
        assertEquals("shared still runs as the lead", lead.id, plan(SubAgentRequest(task = "t", agentName = "Critic"), after).childAssistantId)
        assertEquals(
            "none now runs as its member",
            CrewIds.member(lead.id.toString(), scout.id),
            plan(SubAgentRequest(task = "t", agentName = "Scout"), after).childAssistantId,
        )
    }
}

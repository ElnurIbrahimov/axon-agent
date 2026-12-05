package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: what a child chat gets from its roster entry, fixed at dispatch. The persona is
 * its SYSTEM prompt (with his lessons), memory "none" means none, the agent's limits are the
 * ceiling, a request model_id still wins, and an ad-hoc run takes the lead's sub-agent defaults
 * (fields that used to have no reader at all).
 */
class SubAgentOverlayTest {

    private val fast = Model(id = Uuid.random(), modelId = "deepseek-chat", displayName = "DeepSeek", type = ModelType.CHAT)
    private val big = Model(id = Uuid.random(), modelId = "kimi-k2", displayName = "Kimi", type = ModelType.CHAT)
    private val providers = listOf(ProviderSetting.OpenAI(name = "P", enabled = true, models = listOf(fast, big)))

    private val scout = SubAgentProfile(
        name = "Scout",
        description = "web research",
        systemPrompt = "You are Scout, a careful researcher.",
        modelId = fast.id,
        lessons = listOf("Skip SEO blogs", "  ", "arXiv first"),
        maxTrips = 20,
        timeoutSeconds = 120,
        maxTokensPerRun = 50_000,
    )
    private val lead = Assistant(name = "Axon", systemPrompt = "You are Axon.", subAgents = listOf(scout))

    private fun plan(
        request: SubAgentRequest,
        parent: Assistant = lead,
        assistants: List<Assistant> = listOf(lead),
    ): SubAgentChildPlan =
        (SubAgentOverlay.plan(request, parent, emptyList(), assistants, providers) as SubAgentOverlay.Result.Ok).plan

    @Test
    fun `the persona and its lessons become the child's system prompt`() {
        val plan = plan(SubAgentRequest(task = "find prior art", agentName = "Scout"))
        assertTrue(plan.systemPrompt.startsWith("You are Scout, a careful researcher."))
        assertTrue(plan.systemPrompt.contains("- Skip SEO blogs"))
        assertTrue(plan.systemPrompt.contains("- arXiv first"))
        assertFalse("blank lessons are dropped", plan.systemPrompt.contains("- \n"))
        assertFalse("the lead's own prompt is not the child's", plan.systemPrompt.contains("You are Axon."))
        assertEquals("Scout", plan.agentName)
        assertEquals(scout.id.toString(), plan.agentId)
    }

    @Test
    fun `at most the newest ten lessons ride along`() {
        val lessons = (1..14).map { "lesson $it" }
        val persona = SubAgentOverlay.persona(scout.copy(lessons = lessons), linked = null, parent = lead)
        assertFalse(persona.contains("- lesson 4\n"))
        assertTrue(persona.contains("- lesson 5"))
        assertTrue(persona.contains("- lesson 14"))
    }

    @Test
    fun `memory none means memory off, shared keeps the lead's scope`() {
        val none = plan(SubAgentRequest(task = "t", agentName = "Scout"))
        assertEquals(false, none.memoryEnabled)
        assertEquals(lead.id, none.childAssistantId)

        val sharedLead = lead.copy(subAgents = listOf(scout.copy(memory = "shared")))
        val shared = plan(SubAgentRequest(task = "t", agentName = "Scout"), parent = sharedLead, assistants = listOf(sharedLead))
        assertNull("shared = the lead's own memory setting", shared.memoryEnabled)
        assertEquals(sharedLead.id, shared.childAssistantId)

        val ownUnlinked = lead.copy(subAgents = listOf(scout.copy(memory = "own")))
        assertEquals(
            "own needs a linked assistant; without one it is none",
            false,
            plan(SubAgentRequest(task = "t", agentName = "Scout"), parent = ownUnlinked, assistants = listOf(ownUnlinked)).memoryEnabled,
        )
        assertEquals("an unknown memory value reads as none", SubAgentOverlay.MEMORY_NONE, SubAgentOverlay.memoryMode("everything"))
    }

    @Test
    fun `the agent's model is used, and a request model_id still wins`() {
        assertEquals(fast.id, plan(SubAgentRequest(task = "t", agentName = "Scout")).chatModelId)
        assertEquals(big.id, plan(SubAgentRequest(task = "t", agentName = "Scout", modelId = "kimi-k2")).chatModelId)
        val bad = SubAgentOverlay.plan(SubAgentRequest(task = "t", agentName = "Scout", modelId = "nope"), lead, emptyList(), listOf(lead), providers)
        assertTrue("a bad model_id fails loudly", bad is SubAgentOverlay.Result.Failed)
    }

    @Test
    fun `the agent's limits are the ceiling and fill in what the request left out`() {
        val defaults = plan(SubAgentRequest(task = "t", agentName = "Scout"))
        assertEquals(20, defaults.maxTrips)
        assertEquals(120, defaults.timeoutSeconds)
        assertEquals(50_000, defaults.maxTokensPerRun)

        val lower = plan(SubAgentRequest(task = "t", agentName = "Scout", maxTrips = 5, timeoutSeconds = 60))
        assertEquals(5, lower.maxTrips)
        assertEquals(60, lower.timeoutSeconds)

        val higher = plan(SubAgentRequest(task = "t", agentName = "Scout", maxTrips = 29, timeoutSeconds = 900))
        assertEquals("the model cannot ask past the owner's cap", 20, higher.maxTrips)
        assertEquals(120, higher.timeoutSeconds)

        val request = SubAgentOverlay.withPlan(SubAgentRequest(task = "t", agentName = "Scout"), defaults)
        assertEquals(20, request.maxTrips)
        assertEquals(scout.id.toString(), request.agentId)
    }

    @Test
    fun `the agent's tool list is the ceiling`() {
        val scoped = lead.copy(subAgents = listOf(scout.copy(tools = listOf("search_web", "web_fetch"))))
        val own = plan(SubAgentRequest(task = "t", agentName = "Scout"), parent = scoped, assistants = listOf(scoped))
        assertEquals(listOf("search_web", "web_fetch"), own.tools)
        val narrowed = plan(
            SubAgentRequest(task = "t", agentName = "Scout", tools = listOf("web_fetch", "send_sms")),
            parent = scoped,
            assistants = listOf(scoped),
        )
        assertEquals(listOf("web_fetch"), narrowed.tools)
        assertNull("no list anywhere = the safe narrow default", plan(SubAgentRequest(task = "t", agentName = "Scout")).tools)
    }

    @Test
    fun `an ad-hoc run takes the lead's sub-agent defaults`() {
        val withDefaults = lead.copy(subAgentModelId = big.id, subAgentSystemPrompt = "Be brief.")
        val adHoc = plan(SubAgentRequest(task = "t"), parent = withDefaults, assistants = listOf(withDefaults))
        assertEquals(big.id, adHoc.chatModelId)
        assertEquals("Be brief.", adHoc.systemPrompt)
        assertEquals(false, adHoc.memoryEnabled)
        assertNull(adHoc.agentId)

        val bare = plan(SubAgentRequest(task = "t"))
        assertEquals(SubAgentDefaults.DEFAULT_SYSTEM_PROMPT, bare.systemPrompt)
        assertNull("no default model = the lead's own", bare.chatModelId)

        val dangling = lead.copy(subAgentModelId = Uuid.random())
        assertTrue(
            "a sub-agent model that no longer exists fails loudly",
            SubAgentOverlay.plan(SubAgentRequest(task = "t"), dangling, emptyList(), listOf(dangling), providers) is SubAgentOverlay.Result.Failed,
        )
    }

    @Test
    fun `a registered child honours its stored persona and leaves recent chats out`() {
        val owner = lead.copy(allowConversationSystemPrompt = false, enableRecentChatsReference = true)
        val child = SubAgentOverlay.forChildRun(owner, isChild = true)
        assertTrue(child.allowConversationSystemPrompt)
        assertFalse(child.enableRecentChatsReference)
        assertEquals("an ordinary chat is untouched", owner, SubAgentOverlay.forChildRun(owner, isChild = false))
    }

    @Test
    fun `the child chat stores the persona and the memory choice`() {
        val conversation = subAgentRunConversation(
            lead.id,
            SubAgentRequest(task = "t", label = "prior art"),
            chatModelId = fast.id,
            parentEphemeral = false,
            systemPrompt = "You are Scout.",
            memoryEnabled = false,
        )
        assertEquals("You are Scout.", conversation.customSystemPrompt)
        assertEquals(false, conversation.memoryEnabled)
        assertEquals("[Sub-agent] prior art", conversation.title)
    }
}

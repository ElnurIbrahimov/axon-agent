package me.rerere.rikkahub.room

import me.rerere.rikkahub.ui.components.room.ModelFamily
import me.rerere.rikkahub.ui.components.room.RoomModelMix
import me.rerere.rikkahub.ui.components.room.RoomTemplate
import me.rerere.rikkahub.ui.components.room.RoomTemplates
import me.rerere.rikkahub.ui.components.room.voiceCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** One-tap room templates, model families and "Mix models". */
class RoomTemplatesTest {

    // ---- model families ----

    @Test
    fun `a model id names its family`() {
        assertEquals("anthropic", ModelFamily.of("claude-opus-4-5")?.key)
        assertEquals("anthropic", ModelFamily.of("anthropic/claude-sonnet-4.5")?.key)
        assertEquals("deepseek", ModelFamily.of("deepseek-v4.1-flash")?.key)
        assertEquals("deepseek", ModelFamily.of("deepseek-r1-distill-qwen-32b")?.key)
        assertEquals("openai", ModelFamily.of("gpt-5-mini")?.key)
        assertEquals("openai", ModelFamily.of("o3")?.key)
        assertEquals("openai", ModelFamily.of("o4-mini")?.key)
        assertEquals("google", ModelFamily.of("gemini-2.5-pro")?.key)
        assertEquals("qwen", ModelFamily.of("qwen/qwen3-235b-a22b:free")?.key)
        assertEquals("moonshot", ModelFamily.of("kimi-k2")?.key)
        assertEquals("zhipu", ModelFamily.of("glm-4.6")?.key)
        assertEquals("xai", ModelFamily.of("grok-4")?.key)
        assertEquals("meta", ModelFamily.of("llama-3.3-70b-instruct")?.key)
        assertEquals("mistral", ModelFamily.of("magistral-medium")?.key)
        assertNull(ModelFamily.of("omni-moderation"))
        assertNull(ModelFamily.of("my-local-model"))
        assertEquals("a custom id falls back to the display name", "deepseek", ModelFamily.of("fast", "DeepSeek V4")?.key)
    }

    @Test
    fun `the header names the family once`() {
        assertEquals("Claude Opus 4.5", ModelFamily.headerLine("Claude Opus 4.5"))
        assertEquals("GPT · o3", ModelFamily.headerLine("o3"))
        assertEquals("DeepSeek · My fast model", ModelFamily.headerLine("My fast model", "deepseek-chat"))
        assertEquals("My fast model", ModelFamily.headerLine("My fast model"))
    }

    // ---- mix models ----

    private val claudeA = Uuid.parse("10000000-0000-0000-0000-000000000001")
    private val claudeB = Uuid.parse("10000000-0000-0000-0000-000000000002")
    private val deepseek = Uuid.parse("20000000-0000-0000-0000-000000000001")
    private val gpt = Uuid.parse("30000000-0000-0000-0000-000000000001")
    private val options = listOf(
        RoomModelMix.Option(claudeA, "anthropic"),
        RoomModelMix.Option(claudeB, "anthropic"),
        RoomModelMix.Option(deepseek, "deepseek"),
        RoomModelMix.Option(gpt, "openai"),
    )
    private val m1 = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val m2 = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val m3 = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val m4 = Uuid.parse("dddddddd-0000-0000-0000-000000000004")

    @Test
    fun `mixing spreads members over the families, the host keeps its model`() {
        val changes = RoomModelMix.mix(listOf(m1, m2, m3), current = { claudeA }, options = options)
        assertEquals(mapOf(m2 to deepseek, m3 to gpt), changes)
    }

    @Test
    fun `a room already mixed is left alone, and one family cannot mix`() {
        val now = mapOf(m1 to claudeA, m2 to deepseek, m3 to gpt)
        assertTrue(RoomModelMix.mix(listOf(m1, m2, m3), current = { now[it] }, options = options).isEmpty())
        val oneFamily = options.filter { it.family == "anthropic" }
        assertTrue(RoomModelMix.mix(listOf(m1, m2), current = { claudeA }, options = oneFamily).isEmpty())
        assertTrue(RoomModelMix.canMix(options))
        assertTrue(!RoomModelMix.canMix(oneFamily))
    }

    @Test
    fun `more members than families share them evenly`() {
        val two = options.filter { it.family != "openai" }
        val now = mapOf(m1 to claudeA, m2 to claudeB, m3 to deepseek, m4 to claudeA)
        val changes = RoomModelMix.mix(listOf(m1, m2, m3, m4), current = { now[it] }, options = two)
        assertEquals(mapOf(m2 to deepseek), changes)
    }

    @Test
    fun `a member on a model he cannot use any more gets one he can`() {
        val gone = Uuid.random()
        val changes = RoomModelMix.mix(listOf(m1, m2), current = { if (it == m1) claudeA else gone }, options = options)
        assertEquals(mapOf(m2 to deepseek), changes)
    }

    // ---- templates ----

    @Test
    fun `every template agent has a role, a short voice card and its own colour`() {
        RoomTemplate.entries.forEach { template ->
            val agents = RoomTemplates.agents(template)
            assertTrue(template.name, agents.size in RoomScheduler.MIN_MEMBERS..RoomScheduler.MAX_MEMBERS)
            assertEquals("distinct colours in $template", agents.size, agents.map { it.kiln }.toSet().size)
            agents.forEach { agent ->
                assertTrue(agent.name, agent.role.isNotBlank() && agent.prompt.isNotBlank())
                assertTrue("${agent.name}'s card fits a turn", agent.voice.isNotBlank() && agent.voice.length <= RoomVoiceCard.MAX_CHARS)
            }
        }
        assertTrue("the board keeps its own memories", RoomTemplates.agents(RoomTemplate.BOARD).all { it.memory })
        assertTrue("the crew's searchers search", RoomTemplates.agents(RoomTemplate.RESEARCH).count { it.webSearch } >= 2)
    }

    @Test
    fun `a template adds new agents and never reuses his`() {
        val built = RoomTemplates.build(RoomTemplate.BOARD, existingNames = listOf("Penny", "Rex"), options = options, defaultModel = claudeA)
        assertEquals(listOf("Penny 2", "Hale", "Cora"), built.map { it.name })
        assertEquals(3, built.map { it.id }.toSet().size)
        built.forEach { agent ->
            assertTrue(agent.roomRole.isNotBlank())
            assertTrue(agent.voiceCard.isNotBlank())
            assertNotNull(agent.accent)
            assertTrue(agent.enableMemory)
        }
        assertNull("the first keeps his default model", built[0].chatModelId)
        assertEquals(deepseek, built[1].chatModelId)
        assertEquals(gpt, built[2].chatModelId)
    }

    @Test
    fun `with one family every template agent uses his default model`() {
        val oneFamily = options.filter { it.family == "anthropic" }
        val built = RoomTemplates.build(RoomTemplate.SPARRING, existingNames = emptyList(), options = oneFamily, defaultModel = claudeA)
        assertTrue(built.all { it.chatModelId == null })
    }

    @Test
    fun `an agent made in the sheet keeps its role and voice and a free name`() {
        val agent = RoomTemplates.newAgent("  Rex ", "Numbers", "blunt, short", existingNames = listOf("Rex"))
        assertEquals("Rex 2", agent.name)
        assertEquals("Numbers", agent.roomRole)
        assertEquals("blunt, short", agent.voiceCard)
    }
}

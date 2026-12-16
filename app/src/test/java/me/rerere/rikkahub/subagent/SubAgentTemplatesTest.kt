package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomVoiceCard
import me.rerere.rikkahub.ui.components.room.RoomModelMix
import me.rerere.rikkahub.ui.components.room.RoomTemplate
import me.rerere.rikkahub.ui.components.room.RoomTemplates
import me.rerere.rikkahub.ui.components.room.voiceCard
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Batch 4 Team, Crew (B7c) - the crew member templates, one list for the add sheet and for the
 * one-tap crew chats, and the abilities. A crew member runs headless, so what it is given must
 * run with nobody there to approve it; page reads come only with his web grant, and never
 * together with reads of his own data.
 */
class SubAgentTemplatesTest {

    @Test
    fun `the five templates are distinct, short and inside the engine's limits`() {
        val all = SubAgentTemplates.all
        assertEquals(SubAgentTemplateKind.entries.toSet(), all.map { it.kind }.toSet())
        assertEquals(all.size, all.map { it.name.lowercase() }.toSet().size)
        assertEquals(all.size, all.map { it.accent }.toSet().size)
        all.forEach { template ->
            assertTrue(template.name, template.description.length <= SubAgentTemplates.DESCRIPTION_MAX)
            assertTrue(template.name, template.persona.isNotBlank() && template.persona.length < 700)
            assertNotNull(template.name, Kiln.fromWire(template.accent))
            assertTrue(template.name, template.maxTrips in 1..SubAgentDefaults.MAX_MAX_TRIPS)
            assertTrue(template.name, template.timeoutSeconds in 1..SubAgentDefaults.MAX_TIMEOUT_SECONDS)
            // The sheet shows every template limit as one of its choices.
            assertTrue(template.name, template.maxTrips in SubAgentTemplates.STEP_CHOICES)
            assertTrue(template.name, template.timeoutSeconds / 60 in SubAgentTemplates.MINUTE_CHOICES)
            assertTrue(template.name, template.maxTokensPerRun in SubAgentTemplates.TOKEN_CHOICES)
            assertEquals(template.name, SubAgentTemplates.MEMORY_NONE, template.memory)
        }
    }

    @Test
    fun `every template ability runs unattended, and page reads come only with the web grant`() {
        SubAgentTemplates.all.forEach { template ->
            val profile = SubAgentTemplates.profile(template, emptyList())
            val tools = profile.tools!!
            tools.forEach { tool ->
                val pageRead = tool in SubAgentAbility.READ_PAGES.tools
                assertTrue("${template.name}: $tool", SubAgentTemplates.offerable(tool) || (pageRead && profile.readsWeb))
            }
            assertFalse("${template.name} mixes page reads with private reads", profile.readsWeb && SubAgentTemplates.readsPrivate(tools))
        }
    }

    @Test
    fun `screen, phone and ask-every-time tools are never offered`() {
        val never = DeviceLock.SCREEN_TOOLS + me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.SCOPED_SCREEN_TOOLS +
            listOf("termux_run_command", "web_fetch", "web_extract", "subagent_dispatch", "send_sms", "mcp__server__tool")
        never.forEach { assertFalse(it, SubAgentTemplates.offerable(it)) }
        SubAgentAbility.entries.filter { !it.readsWeb }.flatMap { it.tools }.forEach {
            assertTrue("preset tool $it must run unattended", SubAgentTemplates.offerable(it))
        }
        val custom = SubAgentTemplates.customChoices()
        assertTrue("search_web" in custom)
        custom.forEach { assertTrue(it, SubAgentTemplates.offerable(it)) }
    }

    @Test
    fun `a template profile gets a unique name, and the sceptic another model family`() {
        val researcher = SubAgentTemplates.of(SubAgentTemplateKind.RESEARCHER)
        val profile = SubAgentTemplates.profile(researcher, listOf("researcher", "Researcher 2"))
        assertEquals("Researcher 3", profile.name)
        assertEquals(researcher.persona, profile.systemPrompt)
        assertTrue(profile.readsWeb)
        assertTrue(SubAgentTemplates.of(SubAgentTemplateKind.SCEPTIC).otherModelFamily)

        val deepseek = Uuid.random()
        val deepseekToo = Uuid.random()
        val claude = Uuid.random()
        val options = listOf(deepseek to "deepseek", deepseekToo to "deepseek", claude to "anthropic")
        assertEquals(claude, SubAgentTemplates.otherFamilyModel("deepseek", options))
        assertEquals(deepseek, SubAgentTemplates.otherFamilyModel("anthropic", options))
        assertNull("one family only", SubAgentTemplates.otherFamilyModel("deepseek", options.take(2)))
        assertNull("the main family is unknown", SubAgentTemplates.otherFamilyModel(null, options))
    }

    @Test
    fun `reading pages and reading his own data never go together`() {
        val pages = SubAgentTemplates.withAbility(SubAgentProfile(tools = null), SubAgentAbility.READ_PAGES, true)
        assertTrue(pages.readsWeb)
        assertEquals(listOf("web_fetch", "web_extract"), pages.tools)

        assertTrue(SubAgentTemplates.abilityDrops(pages, SubAgentAbility.WORKSPACE_READ))
        val workspace = SubAgentTemplates.withAbility(pages, SubAgentAbility.WORKSPACE_READ, true)
        assertFalse(workspace.readsWeb)
        assertEquals(listOf("workspace_read_file", "workspace_read_folder"), workspace.tools)

        assertTrue(SubAgentTemplates.abilityDrops(workspace, SubAgentAbility.READ_PAGES))
        val back = SubAgentTemplates.withAbility(workspace, SubAgentAbility.READ_PAGES, true)
        assertTrue(back.readsWeb)
        assertFalse(SubAgentTemplates.readsPrivate(back.tools!!))

        val memory = SubAgentTemplates.withTool(back, "memory_search", true)
        assertFalse(memory.readsWeb)
        assertTrue("memory_search" in memory.tools!!)
        assertFalse("web_fetch" in memory.tools!!)
        assertFalse(SubAgentTemplates.abilityDrops(memory, SubAgentAbility.WEB_SEARCH))
    }

    @Test
    fun `abilities switch off cleanly and custom refuses what cannot run alone`() {
        val off = SubAgentTemplates.withAbility(SubAgentProfile(tools = listOf("search_web")), SubAgentAbility.WEB_SEARCH, false)
        assertEquals(emptyList<String>(), off.tools)
        assertEquals(off, SubAgentTemplates.withTool(off, "termux_run_command", true))
        assertEquals(
            setOf(SubAgentAbility.WEB_SEARCH, SubAgentAbility.RESEARCH_DIGEST),
            SubAgentTemplates.abilitiesOf(listOf("search_web", "research_digest", "web_fetch")),
        )
        assertEquals(emptySet<SubAgentAbility>(), SubAgentTemplates.abilitiesOf(null))
        val pagesOff = SubAgentTemplates.withAbility(
            SubAgentProfile(tools = listOf("web_fetch", "web_extract", "search_web"), readsWeb = true),
            SubAgentAbility.READ_PAGES,
            false,
        )
        assertFalse(pagesOff.readsWeb)
        assertEquals(listOf("search_web"), pagesOff.tools)
    }

    // ---- the one-tap crew chats (was RoomTemplatesTest) ----

    @Test
    fun `every preset member has a role, a short voice card and its own colour`() {
        RoomTemplate.entries.forEach { template ->
            val agents = RoomTemplates.agents(template)
            assertEquals("one list: the preset's members", template.preset.members, agents)
            assertTrue(template.name, agents.size in RoomScheduler.MIN_MEMBERS..RoomScheduler.MAX_MEMBERS)
            assertEquals("distinct colours in $template", agents.size, agents.map { it.accent }.toSet().size)
            agents.forEach { agent ->
                assertNotNull(agent.name, Kiln.fromWire(agent.accent))
                assertTrue(agent.name, agent.description.isNotBlank() && agent.persona.isNotBlank())
                assertTrue("${agent.name}'s card fits a turn", agent.voice.isNotBlank() && agent.voice.length <= RoomVoiceCard.MAX_CHARS)
            }
        }
        assertTrue("the board keeps its own memories", RoomTemplates.agents(RoomTemplate.BOARD).all { it.memory == SubAgentTemplates.MEMORY_OWN })
        assertTrue(
            "the crew's searchers search",
            RoomTemplates.agents(RoomTemplate.RESEARCH).count { SubAgentAbility.WEB_SEARCH in it.abilities } >= 2,
        )
    }

    private val claudeA = Uuid.parse("10000000-0000-0000-0000-000000000001")
    private val deepseek = Uuid.parse("20000000-0000-0000-0000-000000000001")
    private val gpt = Uuid.parse("30000000-0000-0000-0000-000000000001")
    private val options = listOf(
        RoomModelMix.Option(claudeA, "anthropic"),
        RoomModelMix.Option(deepseek, "deepseek"),
        RoomModelMix.Option(gpt, "openai"),
    )

    @Test
    fun `a preset adds new agents and never reuses his, with their memory and web search`() {
        val built = RoomTemplates.build(RoomTemplate.BOARD, existingNames = listOf("Penny", "Rex"), options = options, defaultModel = claudeA)
        assertEquals(listOf("Penny 2", "Hale", "Cora"), built.map { it.name })
        assertEquals(3, built.map { it.id }.toSet().size)
        built.forEach { agent ->
            assertTrue(agent.roomRole.isNotBlank())
            assertTrue(agent.voiceCard.isNotBlank())
            assertNotNull(agent.accent)
            assertTrue("own memory: the assistant keeps its memories", agent.enableMemory)
            assertFalse(agent.enableWebSearch)
        }
        assertNull("the first keeps his default model", built[0].chatModelId)
        assertEquals(deepseek, built[1].chatModelId)
        assertEquals(gpt, built[2].chatModelId)

        val research = RoomTemplates.build(RoomTemplate.RESEARCH, existingNames = emptyList(), options = options, defaultModel = claudeA)
        assertEquals(listOf(true, false, false, false), research.map { it.enableMemory })
        assertEquals(listOf(false, true, true, true), research.map { it.enableWebSearch })
    }

    @Test
    fun `with one family every preset member uses his default model`() {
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

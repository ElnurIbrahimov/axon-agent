package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillsToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `use_skill reads metadata directory when display name differs`() = runBlocking {
        val skillDir = tempFolder.newFolder("directory-name")
        skillDir.resolve("SKILL.md").writeText(
            """
                ---
                name: Display Name
                description: Test skill
                ---
                Skill instructions
            """.trimIndent()
        )
        val tool = createSkillTools(
            enabledSkills = setOf("Display Name"),
            allSkills = listOf(
                SkillMetadata(
                    name = "Display Name",
                    description = "Test skill",
                    skillDir = skillDir,
                )
            ),
        ).single()

        val result = tool.execute(
            buildJsonObject {
                put("name", "Display Name")
            }
        )

        assertEquals("Skill instructions", (result.single() as UIMessagePart.Text).text)
    }

    private val soulText = "You are the on-device agent. Act, then report briefly."

    /** An auto-load skill like agent-core: its SOUL.md rides the prompt unless listed instead. */
    private fun coreSkill(): SkillMetadata {
        val dir = tempFolder.newFolder("agent-core")
        dir.resolve("SKILL.md").writeText(
            """
                ---
                name: agent-core
                description: Operating manual for the on-device agent
                auto_load: true
                auto_load_path: SOUL.md
                ---
                Read SOUL.md first.
            """.trimIndent()
        )
        dir.resolve("SOUL.md").writeText(soulText)
        return SkillMetadata(
            name = "agent-core",
            description = "Operating manual for the on-device agent",
            autoLoad = true,
            autoLoadPath = "SOUL.md",
            skillDir = dir,
        )
    }

    private fun prompt(tool: Tool): String = tool.systemPrompt(Model(), emptyList())

    @Test
    fun `an auto-load skill's body is inlined by default`() {
        val tool = createSkillTools(enabledSkills = setOf("agent-core"), allSkills = listOf(coreSkill())).single()
        val prompt = prompt(tool)
        assertTrue(prompt, prompt.contains(soulText))
        assertFalse("an inlined skill is not listed too", prompt.contains("<name>agent-core</name>"))
    }

    @Test
    fun `listed instead of inlined, it is still one use_skill call away`() = runBlocking {
        val tool = createSkillTools(
            enabledSkills = setOf("agent-core"),
            allSkills = listOf(coreSkill()),
            inlineAutoLoad = false,
        ).single()
        val prompt = prompt(tool)
        assertFalse("the persona text stays out of the prompt", prompt.contains(soulText))
        assertTrue(prompt, prompt.contains("<available_skills>"))
        assertTrue(prompt, prompt.contains("<name>agent-core</name>"))
        assertTrue(prompt, prompt.contains("<description>Operating manual for the on-device agent</description>"))

        val opened = tool.execute(
            buildJsonObject {
                put("name", "agent-core")
                put("path", "SOUL.md")
            }
        )
        assertEquals(soulText, (opened.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `in a shared room only a character with its own persona gets the skill listed`() {
        val mainAgent = Assistant()
        val leonie = Assistant(name = "Leonie", systemPrompt = "You are Leonie, a pastry chef who teases everyone.")
        val dana = Assistant(name = "Dana", roomRole = "Knows trains and timetables.")
        val rex = Assistant(name = "Rex", roomVoice = "blunt, short, sceptical")
        val blankish = Assistant(name = "Sam", systemPrompt = "   ")

        // Outside a room with others every assistant keeps the inlined text.
        listOf(mainAgent, leonie, dana, rex, blankish).forEach { assistant ->
            assertTrue(assistant.name, inlinesAutoLoadSkills(assistant, sharedRoom = false))
        }
        // In a room with others: the main agent with no persona keeps it.
        assertTrue(inlinesAutoLoadSkills(mainAgent, sharedRoom = true))
        assertTrue("a blank prompt is no persona", inlinesAutoLoadSkills(blankish, sharedRoom = true))
        // Instructions, a room role or a room voice each make it a character.
        assertFalse(inlinesAutoLoadSkills(leonie, sharedRoom = true))
        assertFalse(inlinesAutoLoadSkills(dana, sharedRoom = true))
        assertFalse(inlinesAutoLoadSkills(rex, sharedRoom = true))
    }
}

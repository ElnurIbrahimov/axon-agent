package me.rerere.rikkahub.ui.pages.extensions.skills

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The zip import had no description check: a skill without "description:" overwrote the
 * installed copy and then never listed. It is now refused before anything is saved.
 */
class SkillZipInstallTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun extracted(skillMd: String): File = tmp.newFolder("zip").also { dir ->
        File(dir, "SKILL.md").writeText(skillMd)
        File(dir, "scripts").mkdirs()
        File(dir, "scripts/run.py").writeText("print(1)")
    }

    @Test
    fun `a zip with no description leaves the existing skill untouched`() {
        val installed = mutableMapOf("weekly-report" to "---\nname: weekly-report\ndescription: Old.\n---\nOld steps.")
        val save: (String, Map<String, ByteArray>) -> Boolean = { name, files ->
            installed[name] = files.getValue("SKILL.md").toString(Charsets.UTF_8)
            true
        }

        val outcome = installExtractedZipSkill(extracted("---\nname: weekly-report\n---\nNew steps."), save)

        assertEquals(false to "skill_import_missing_description", outcome)
        assertEquals("---\nname: weekly-report\ndescription: Old.\n---\nOld steps.", installed["weekly-report"])
    }

    @Test
    fun `a zip with a description installs every file`() {
        val saved = mutableMapOf<String, Map<String, ByteArray>>()

        val outcome = installExtractedZipSkill(
            extracted("---\nname: weekly-report\ndescription: Use for the Friday report.\n---\nNew steps."),
        ) { name, files -> saved[name] = files; true }

        assertEquals(true to "weekly-report", outcome)
        assertEquals(setOf("SKILL.md", "scripts/run.py"), saved.getValue("weekly-report").keys)
    }
}

package me.rerere.rikkahub.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Skills the agent installed arrived without scripts/ and references/: the install tool fetched
 * SKILL.md alone. A GitHub skill folder, or a link to its SKILL.md, now goes through the folder
 * walker. Names follow the Agent Skills spec's 64-character limit instead of 40.
 */
class SkillFolderInstallTest {

    @Test
    fun `repo and tree URLs name the folder`() {
        assertEquals(
            GitHubSkillFolder("anthropics", "skills", "main", "skills/pdf"),
            githubSkillFolder("https://github.com/anthropics/skills/tree/main/skills/pdf/"),
        )
        assertEquals(
            GitHubSkillFolder("someone", "my-skill", "HEAD", ""),
            githubSkillFolder("https://github.com/someone/my-skill"),
        )
    }

    @Test
    fun `a link to a SKILL md installs the folder around it`() {
        val folder = GitHubSkillFolder("anthropics", "skills", "main", "skills/xlsx")
        assertEquals(folder, githubSkillFolder("https://github.com/anthropics/skills/blob/main/skills/xlsx/SKILL.md"))
        assertEquals(folder, githubSkillFolder("https://raw.githubusercontent.com/anthropics/skills/main/skills/xlsx/SKILL.md"))
        assertEquals(
            GitHubSkillFolder("o", "r", "dev", ""),
            githubSkillFolder("https://raw.githubusercontent.com/o/r/dev/SKILL.md"),
        )
    }

    @Test
    fun `other URLs keep the single-file path`() {
        assertNull(githubSkillFolder("https://example.com/skills/pdf/SKILL.md"))
        assertNull(githubSkillFolder("https://raw.githubusercontent.com/o/r/main/skills/pdf/README.md"))
        assertNull(githubSkillFolder("https://github.com/o/r/blob/main/notes.md"))
    }

    @Test
    fun `names may be as long as the spec allows`() {
        assertTrue(isValidSkillName("a".repeat(41)))
        assertTrue(isValidSkillName("a".repeat(MAX_SKILL_NAME_CHARS)))
        assertFalse(isValidSkillName("a".repeat(MAX_SKILL_NAME_CHARS + 1)))
        assertEquals(64, MAX_SKILL_NAME_CHARS)

        val name = "spreadsheet-cleanup-and-monthly-report-builder" // 46 chars
        val body = "---\nname: $name\ndescription: x\n---\nbody"
        val result = SkillUrlImporter(skillManager = TempDirSkillSaver()).importFromText(body, sourceLabel = null)
        assertTrue("expected Ok, got $result", result is SkillUrlImporter.Result.Ok)
    }

    @Test
    fun `the folder gate refuses a SKILL md with no description, no name or a bad name`() {
        // importFolder runs this before any file is downloaded or the folder swapped; that order
        // is pinned in SkillImportCapsTest.
        val refusal = skillFolderRefusal("---\nname: weekly-report\n---\nNew steps.")
        assertTrue("expected a refusal, got $refusal", refusal?.contains("nothing was changed") == true)
        assertNull(skillFolderRefusal("---\nname: weekly-report\ndescription: Use for the Friday report.\n---\nbody"))
        assertTrue(skillFolderRefusal("---\ndescription: x\n---\nbody")!!.contains("'name'"))
        assertTrue(skillFolderRefusal("---\nname: BAD NAME\ndescription: x\n---\nbody")!!.contains("Invalid skill name"))
    }
}

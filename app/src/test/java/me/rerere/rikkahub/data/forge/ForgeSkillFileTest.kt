package me.rerere.rikkahub.data.forge

import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 5.2 - an approved forge skill must be a skill the app can actually list.
 *
 * The proposal used to stage `draft.body` as SKILL.md. `SkillManager.parseSkillFile` returns null
 * unless the YAML frontmatter carries non-blank `name` and `description`, so every approved draft
 * was invisible to `listSkills()` - absent from the Skills page, never offered to the model, never
 * runnable. The forge loop was a no-op with a green test (that test read `draft.body` directly,
 * bypassing the file the app installs).
 *
 * These tests read the parsed frontmatter, i.e. the same path the listing uses.
 */
class ForgeSkillFileTest {

    private fun draft(
        name: String = "release-notes-runner",
        description: String = "Summarise a release branch into user-facing notes",
        body: String = "# Release notes runner\n\n1. Read the branch's commits.\n2. Group them.\n",
    ) = ForgeDraft(
        name = name,
        title = "Release notes runner",
        description = description,
        body = body,
        rationale = "two runs failed while writing notes by hand",
        evidence = emptyList(),
    )

    @Test
    fun `the staged file carries the header SkillManager requires`() {
        val content = forgeSkillFile(draft())
        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals("release-notes-runner", frontmatter["name"])
        assertEquals(
            "Summarise a release branch into user-facing notes",
            frontmatter["description"],
        )
        // YAML reads `false` as a boolean, and SkillFrontmatter.get() only returns strings, so
        // the flag is asserted on the text: what matters is that it is explicit and false.
        assertTrue(content.contains("auto_load: false"))
    }

    @Test
    fun `the body survives byte for byte after the header`() {
        val source = draft()
        val body = SkillFrontmatterParser.extractBody(forgeSkillFile(source))

        assertEquals(source.body.trimStart(), body)
    }

    @Test
    fun `a description with a colon, quotes and a newline still parses as one scalar`() {
        val content = forgeSkillFile(
            draft(description = "Group commits by type: feat, fix, \"chore\"\nand summarise them"),
        )
        val frontmatter = SkillFrontmatterParser.parse(content)

        assertEquals(
            "Group commits by type: feat, fix, \"chore\" and summarise them",
            frontmatter["description"],
        )
    }

    @Test
    fun `a name the draft validator rejects never reaches this file`() {
        // The stage path validates first (ForgeDraftValidation.NAME_REGEX); this pins the shape
        // the builder relies on so a future caller cannot pass a name YAML would need to quote.
        assertTrue(ForgeDraftValidation.NAME_REGEX.matches(draft().name))
        assertTrue(!ForgeDraftValidation.NAME_REGEX.matches("Release Notes"))
    }
}

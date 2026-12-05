package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillTermuxBridgeTest {

    @Test
    fun `an import takes SKILL md first and every file beside it`() {
        val plan = SkillTermuxBridge.planImport(
            "120\treferences/style.md\n2048\tSKILL.md\n300\tscripts/build.sh\n"
        ).getOrThrow()
        assertEquals(listOf("SKILL.md", "references/style.md", "scripts/build.sh"), plan.files.map { it.path })
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `an imported folder never brings the bundled-skill sentinels`() {
        // A copied .seeded / .core-bundled-hash would make an import pass as bundled: no
        // provenance line, auto-load allowed.
        val plan = SkillTermuxBridge.planImport(
            "100\tSKILL.md\n10\t.seeded\n64\t.core-bundled-hash\n20\t.env.example\n"
        ).getOrThrow()
        assertEquals(listOf("SKILL.md", ".env.example"), plan.files.map { it.path })
        assertEquals(listOf(".core-bundled-hash", ".seeded"), plan.skipped.sorted())
    }

    @Test
    fun `oversized files are skipped and named, not silently dropped`() {
        val plan = SkillTermuxBridge.planImport(
            "100\tSKILL.md\n${SkillTermuxBridge.MAX_FILE_BYTES + 1}\tassets/video.mp4\n"
        ).getOrThrow()
        assertEquals(listOf("SKILL.md"), plan.files.map { it.path })
        assertEquals(listOf("assets/video.mp4"), plan.skipped)
    }

    @Test
    fun `a folder without SKILL md or a Termux error fails`() {
        assertEquals("no_skill_md", SkillTermuxBridge.planImport("10\treadme.md\n").exceptionOrNull()?.message)
        assertEquals("not_found", SkillTermuxBridge.planImport("rk_err=not_found\n").exceptionOrNull()?.message)
    }

    @Test
    fun `paths and names cannot escape the skill folder`() {
        assertFalse(SkillTermuxBridge.isSafeRelativePath("../secrets"))
        assertFalse(SkillTermuxBridge.isSafeRelativePath("/etc/passwd"))
        assertTrue(SkillTermuxBridge.isSafeRelativePath("references/a.md"))
        assertFalse(SkillTermuxBridge.isSafeName(".."))
        assertFalse(SkillTermuxBridge.isSafeName("a/b"))
        assertTrue(SkillTermuxBridge.isSafeName("chapter-writing"))
    }

    @Test
    fun `scripts and shebang files become executable`() {
        assertTrue(SkillTermuxBridge.isExecutable("scripts/run.py", "print(1)".toByteArray()))
        assertTrue(SkillTermuxBridge.isExecutable("tool", "#!/bin/sh\n".toByteArray()))
        assertFalse(SkillTermuxBridge.isExecutable("references/a.md", "# Title".toByteArray()))
    }

    @Test
    fun `both directions ask and never run unattended`() {
        listOf("skill_import_from_termux", "skill_export_to_termux").forEach {
            assertTrue(it, it in ToolApprovalDefaults.ALWAYS_ASK)
            assertFalse(it, ToolApprovalDefaults.allowedUnattended(it))
            assertFalse(it, ToolApprovalDefaults.allowsAlwaysAllow(it))
        }
    }
}

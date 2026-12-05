package me.rerere.rikkahub.skills.js

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6.4 - run_js must refuse a skill that is not in the calling assistant's
 * enabled-skills list, and the gate must run BEFORE the stored secret is read. The
 * execute body is not constructible without an Android Context, so the ordering
 * contract is pinned by source scan: refusal first, secret read after.
 */
class RunJsEnabledSkillsWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `gate runs before the secret read and carries the refusal code`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/skills/js/RunJsTool.kt").readText().replace("\r\n", "\n")

        val gateIdx = src.indexOf("if (skillName !in enabledSkillsProvider())")
        val secretIdx = src.indexOf("secretsStore.get(skillName")
        assertTrue("gate must exist", gateIdx >= 0)
        assertTrue("secret read must exist", secretIdx >= 0)
        assertTrue("the enabled-skills gate must run BEFORE the secret read", gateIdx < secretIdx)
        assertTrue("refusal code must be stable", src.contains("\"skill_not_enabled\""))
        assertTrue("provider param must exist", src.contains("enabledSkillsProvider: () -> Set<String>"))
    }

    @Test
    fun `LocalTools supplies the caller-assistant provider`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "run_js registration must pass enabledSkillsProvider",
            src.contains("enabledSkillsProvider = {"),
        )
        assertTrue(
            "provider must resolve the calling assistant",
            src.contains("invocationContext.callerAssistantId"),
        )
    }
}

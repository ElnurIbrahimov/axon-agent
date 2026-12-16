package me.rerere.rikkahub.data.ai.tools

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E9: ShellRisk is a hand-written reading of bash, and each new spelling rule added to it has been
 * a new place to be wrong. It is frozen: a fix to what it reads wrong keeps the file within this
 * budget, and a new rule goes in an allow-list grammar such as [HostGrantGrammar]. The budget only
 * goes down; lower it when the file shrinks.
 */
class ShellRiskLineBudgetTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `ShellRisk stays within its line budget`() {
        val file = File(repoRoot(), "app/src/main/java/me/rerere/rikkahub/data/ai/tools/ShellRisk.kt")
        val lines = file.useLines { it.count() }
        assertTrue(
            "ShellRisk.kt has $lines lines, over its budget of $LINE_BUDGET. Fix the reading inside the budget, " +
                "or put a new rule in an allow-list grammar (HostGrantGrammar) instead.",
            lines <= LINE_BUDGET,
        )
    }

    private companion object {
        /** Measured 2026-12-13 after the T1/T2/T7 fixes and their review. */
        const val LINE_BUDGET = 2271
    }
}

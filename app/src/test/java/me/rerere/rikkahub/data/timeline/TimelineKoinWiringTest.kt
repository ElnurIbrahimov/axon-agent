package me.rerere.rikkahub.data.timeline

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pin for the Timeline crash on the real device: TimelineSources adapters
 * resolve their DAOs THROUGH Koin, so every DAO a source takes must have a Koin
 * definition in DataSourceModule - a DAO created only inline (AppModule) crashes at
 * navigation time with NoDefinitionFoundException, invisible to compile + JVM tests.
 */
class TimelineKoinWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `every timeline source DAO has a Koin definition`() {
        val module = read("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt")
        // source fn -> required DAO accessor on AppDatabase (see TimelineSources).
        val required = mapOf(
            "conversations" to "conversationDao",
            "memories" to "memoryDao",
            "artifacts" to "artifactDao",
            "research" to "researchRunDao",
            "runs" to "agentRunDao",
            "jobs" to "scheduledJobRunDao",
        )
        for ((source, dao) in required) {
            assertTrue(
                "TimelineSources.$source needs a Koin single for $dao()",
                module.contains("get<AppDatabase>().$dao()"),
            )
        }
    }
}

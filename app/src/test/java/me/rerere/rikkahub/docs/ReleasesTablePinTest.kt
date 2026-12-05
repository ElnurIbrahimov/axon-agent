package me.rerere.rikkahub.docs

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 C38 - the release-history table is the fork's release identity record (no CI, no
 * push; the last row is what "the current release" means). Pin its last row to the build
 * version so the table can never drift behind `app/build.gradle.kts` again (the audit found
 * date/hash drift on 8 rows and a 4-row-version gap).
 */
class ReleasesTablePinTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from " + System.getProperty("user.dir"))
    }

    @Test
    fun `the last release row matches the build version`() {
        val gradle = repoFile("app/build.gradle.kts").readText().replace("\r\n", "\n")
        val versionName = gradle.substringAfter("versionName = \"").substringBefore("\n").trim().trim('"')
        val versionCode = gradle.substringAfter("versionCode = ").substringBefore("\n").trim()

        val table = repoFile("docs/releases.md").readText().replace("\r\n", "\n")
        val rows = table.lines().filter { it.startsWith("| v") && it.contains("myagent") }
        assertTrue("release table must have rows", rows.isNotEmpty())
        val last = rows.last()
        val cells = last.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        // | Tag | Commit | Version | VersionCode | Date |
        assertEquals("last row tag", "v$versionName", cells[0])
        assertEquals("last row version", versionName, cells[2])
        assertEquals("last row versionCode", versionCode, cells[3])
        val date = cells[4]
        assertTrue(
            "last row needs an ISO date, got '$date'",
            date.length == 10 && date.count { it == '-' } == 2 && date.all { it.isDigit() || it == '-' },
        )
    }
}

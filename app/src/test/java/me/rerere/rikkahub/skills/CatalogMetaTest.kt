package me.rerere.rikkahub.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - catalog install markers + update detection: marker round-trips, the
 * update rule matrix, entry freshness parsing, and the temp-saver write path. (The
 * fetch-path marker write itself is pinned by source scan: this fork's :app tests have no
 * MockWebServer, so importFromUrl cannot be driven against a local server here.)
 */
class CatalogMetaTest {

    @Test
    fun `marker round-trips and rejects garbage`() {
        val marker = CatalogInstallMarker(
            catalogVersion = 3,
            updatedAt = "2026-09-29T10:00:00Z",
            sourceUrl = "https://example.com/catalog.json",
            installedAtEpochMs = 1_800_000_000_000L,
        )
        val decoded = parseCatalogInstallMarker(catalogInstallMarkerJson(marker))
        assertEquals(marker, decoded)
        assertNull(parseCatalogInstallMarker("not json"))
        assertNull(parseCatalogInstallMarker(""))
    }

    @Test
    fun `update rule matrix`() {
        val marker = CatalogInstallMarker(catalogVersion = 2, updatedAt = "2026-09-29T10:00:00Z")
        // newer stamp -> update
        assertTrue(catalogUpdateAvailable("2026-09-30T10:00:00Z", marker, 2))
        // same stamp, same version -> no update
        assertFalse(catalogUpdateAvailable("2026-09-29T10:00:00Z", marker, 2))
        // catalog version moved on -> update even without a newer stamp
        assertTrue(catalogUpdateAvailable("2026-09-29T10:00:00Z", marker, 3))
        // entry without a stamp -> nothing to compare
        assertFalse(catalogUpdateAvailable(null, marker, 5))
        assertFalse(catalogUpdateAvailable("  ", marker, 5))
        // not installed from a catalog -> no badge
        assertFalse(catalogUpdateAvailable("2026-09-30T10:00:00Z", null, 9))
        // marker without a stamp: only a version bump can flag it
        assertFalse(catalogUpdateAvailable("2026-09-30T10:00:00Z", CatalogInstallMarker(catalogVersion = 3), 3))
        assertTrue(catalogUpdateAvailable("2026-09-30T10:00:00Z", CatalogInstallMarker(catalogVersion = 3), 4))
    }

    @Test
    fun `entry freshness field parses with and without updated_at`() {
        val withStamp = parseSkillCatalogJson(
            """{"version": 2, "skills": [{"name": "a", "title": "A", "description": "d", "updated_at": "2026-09-29T00:00:00Z"}]}"""
        )
        assertEquals("2026-09-29T00:00:00Z", withStamp.skills.single().updatedAt)

        val without = parseSkillCatalogJson(
            """{"version": 2, "skills": [{"name": "a", "title": "A", "description": "d"}]}"""
        )
        assertNull(without.skills.single().updatedAt)
    }

    @Test
    fun `temp saver writes the marker beside the skill`() {
        val saver = TempDirSkillSaver()
        saver.saveSkill(
            "marker-skill",
            """
            ---
            name: marker-skill
            description: x
            ---
            body
            """.trimIndent(),
        )
        val json = catalogInstallMarkerJson(CatalogInstallMarker(catalogVersion = 1, sourceUrl = "https://e.com/c.json"))
        assertTrue(saver.writeCatalogMeta("marker-skill", json))
        assertEquals(json, saver.readCatalogMeta("marker-skill"))
        assertFalse("missing skill dir -> false", saver.writeCatalogMeta("nope", json))
    }

    @Test
    fun `importer writes the marker on catalog installs`() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !java.io.File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        val src = java.io.File(dir ?: error("repo root not found"), "app/src/main/java/me/rerere/rikkahub/skills/SkillUrlImporter.kt").readText().replace("\r\n", "\n")
        assertTrue("origin param", src.contains("origin: CatalogInstallMarker? = null"))
        assertTrue("marker write", src.contains("skillManager.writeCatalogMeta(result.metadata.name, catalogInstallMarkerJson(origin))"))
        assertTrue("saver seam", src.contains("fun writeCatalogMeta(name: String, json: String): Boolean = false"))
    }
}

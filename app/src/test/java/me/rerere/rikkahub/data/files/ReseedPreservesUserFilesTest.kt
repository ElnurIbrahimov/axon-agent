package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6.5 - a re-seed must replace only the files the bundle ships. The old
 * deleteRecursively() wiped user-added notes/assets beside SKILL.md on every
 * bundled-content change; [reseedDeletionSet] is the pure contract pinning the fix.
 */
class ReseedPreservesUserFilesTest {

    @Test
    fun `only bundle-owned files and sentinels are deleted`() {
        val existing = setOf(
            "SKILL.md",
            "notes.md",
            "assets/mine.png",
            "assets/logo.png",
            ".seeded",
            ".core-bundled-hash",
        )
        val bundled = setOf("SKILL.md", "assets/logo.png")

        val deleted = reseedDeletionSet(existing, bundled)

        assertTrue("bundle file must be replaceable", "SKILL.md" in deleted)
        assertTrue("bundle file must be replaceable", "assets/logo.png" in deleted)
        assertTrue("seed sentinel is refreshed", ".seeded" in deleted)
        assertTrue("bundle hash is rewritten", ".core-bundled-hash" in deleted)
        assertFalse("user note must survive a reseed", "notes.md" in deleted)
        assertFalse("user asset must survive a reseed", "assets/mine.png" in deleted)
    }

    @Test
    fun `nothing is deleted when the bundle ships nothing here`() {
        val existing = setOf("a.txt", "b/c.txt")
        val deleted = reseedDeletionSet(existing, setOf("SKILL.md"))
        assertTrue("no bundle-owned files present -> nothing deleted", deleted.isEmpty())
    }

    @Test
    fun `stale files from an older bundle stay - kept is safer than deleted`() {
        // A file the OLD bundle shipped that the new bundle no longer ships is KEPT:
        // preserving user files is the priority; a stale leftover is harmless, a
        // deleted user file is not.
        val existing = setOf("SKILL.md", "old-script.js", "user-data.json")
        val deleted = reseedDeletionSet(existing, setOf("SKILL.md"))
        assertEquals(setOf("SKILL.md"), deleted)
    }
}

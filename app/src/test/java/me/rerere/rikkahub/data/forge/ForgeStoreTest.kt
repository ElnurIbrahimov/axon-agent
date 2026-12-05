package me.rerere.rikkahub.data.forge

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Forge round - staging store on a real (temp) filesystem: roundtrip, crash-tolerance,
 * path-traversal guards, and bounded history.
 */
class ForgeStoreTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("forge-store-test").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun proposal(id: String = "aaaa1111-bbbb-2222-cccc-333344445555") = ForgeProposal(
        id = id,
        createdAtMs = 42L,
        title = "T",
        skillName = "demo-skill",
        description = "d",
        rationale = "r",
    )

    @Test
    fun `save read list remove roundtrip`() {
        val p = proposal()
        assertTrue(ForgeStore.saveProposal(root, p, mapOf("SKILL.md" to "# body")))
        val listed = ForgeStore.listPending(root)
        assertEquals(1, listed.size)
        assertEquals(p.skillName, listed.first().skillName)
        assertEquals(mapOf("SKILL.md" to "# body"), ForgeStore.readSkillFiles(root, p.id))
        assertTrue(ForgeStore.removePending(root, p.id))
        assertTrue(ForgeStore.listPending(root).isEmpty())
    }

    @Test
    fun `unsafe ids are rejected everywhere`() {
        assertFalse(ForgeStore.saveProposal(root, proposal("../evil"), mapOf("SKILL.md" to "x")))
        assertTrue(ForgeStore.readSkillFiles(root, "../../etc").isEmpty())
        assertFalse(ForgeStore.removePending(root, "no/slashes"))
    }

    @Test
    fun `unsafe bundle paths are rejected`() {
        assertFalse(ForgeStore.saveProposal(root, proposal(), mapOf("../escape.md" to "x")))
        assertFalse(ForgeStore.saveProposal(root, proposal(), mapOf("/abs.md" to "x")))
        assertFalse(ForgeStore.saveProposal(root, proposal(), mapOf("a/../b.md" to "x")))
        assertFalse(ForgeStore.saveProposal(root, proposal(), emptyMap()))
    }

    @Test
    fun `a directory without proposal json is skipped not crashed`() {
        val dir = ForgeStore.proposalDir(root, "aaaa1111-bbbb-2222-cccc-333344445555")
        assertTrue(dir.mkdirs())
        File(dir, "skill").mkdirs()
        assertTrue(ForgeStore.listPending(root).isEmpty())
    }

    @Test
    fun `history is newest first and bounded`() {
        repeat(55) { i ->
            ForgeStore.recordHistory(root, proposal().copy(title = "t$i").copy(testNotes = "n$i"))
        }
        val history = ForgeStore.history(root)
        assertEquals(50, history.size)
        assertEquals("t54", history.first().title)
    }

    @Test
    fun `approved proposals leave the pending list`() {
        val p = proposal()
        assertTrue(ForgeStore.saveProposal(root, p, mapOf("SKILL.md" to "# body")))
        ForgeStore.recordHistory(root, p.copy(status = ForgeProposal.STATUS_APPROVED))
        assertTrue(ForgeStore.removePending(root, p.id))
        assertTrue(ForgeStore.listPending(root).isEmpty())
        assertEquals(ForgeProposal.STATUS_APPROVED, ForgeStore.history(root).first().status)
    }

    @Test
    fun `list sorts newest first`() {
        val older = proposal("aaaa1111-bbbb-2222-cccc-333344445555").copy(createdAtMs = 1L)
        val newer = proposal("dddd4444-eeee-5555-ffff-666677778888").copy(createdAtMs = 2L)
        assertTrue(ForgeStore.saveProposal(root, older, mapOf("SKILL.md" to "a")))
        assertTrue(ForgeStore.saveProposal(root, newer, mapOf("SKILL.md" to "b")))
        assertEquals(newer.id, ForgeStore.listPending(root).first().id)
        assertNull(ForgeStore.listPending(root).first().testPassed)
    }
}

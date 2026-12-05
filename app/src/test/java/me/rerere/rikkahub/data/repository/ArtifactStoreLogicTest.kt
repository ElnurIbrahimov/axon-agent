package me.rerere.rikkahub.data.repository

import me.rerere.common.crypto.sha256Hex

import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Artifacts round - pure store logic: title derivation from the document and the content
 * hash used for save-dedupe.
 */
class ArtifactStoreLogicTest {

    private fun artifact(
        id: String,
        hash: String,
        version: Int = 1,
        parentId: String? = null,
    ) = ArtifactEntity(
        id = id,
        title = "Tip Calculator",
        kind = "html",
        content = "x",
        contentHash = hash,
        source = "chat",
        pinned = false,
        parentId = parentId,
        version = version,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `planSave bumps in place when the same document is saved again`() {
        val row = artifact("a", "h")
        assertEquals(
            SavePlan.Bump("a"),
            planSave("h", latestByHash = row, latestByHashIsHead = true, headForTitle = row),
        )
    }

    @Test
    fun `planSave chains edited content as the next revision`() {
        val head = artifact("a", "h1", version = 2)
        assertEquals(
            SavePlan.Insert(parentId = "a", version = 3),
            planSave("h2", latestByHash = null, latestByHashIsHead = false, headForTitle = head),
        )
    }

    @Test
    fun `planSave restores old content as a new revision of the current head`() {
        val old = artifact("a", "h1", version = 1)
        val head = artifact("b", "h2", version = 2)
        assertEquals(
            SavePlan.Insert(parentId = "b", version = 3),
            planSave("h1", latestByHash = old, latestByHashIsHead = false, headForTitle = head),
        )
    }

    @Test
    fun `planSave bumps the head when identical content survives as a stored revision`() {
        val head = artifact("b", "h", version = 2)
        assertEquals(
            SavePlan.Bump("b"),
            planSave("h", latestByHash = null, latestByHashIsHead = false, headForTitle = head),
        )
    }

    @Test
    fun `planSave inserts a fresh first revision when nothing matches`() {
        assertEquals(
            SavePlan.Insert(parentId = null, version = 1),
            planSave("hx", latestByHash = null, latestByHashIsHead = false, headForTitle = null),
        )
    }

    @Test
    fun `title derives from the title tag`() {
        assertEquals(
            "Tip Calculator",
            deriveArtifactTitle("html", "<html><head><title>Tip Calculator</title></head><body></body></html>"),
        )
    }

    @Test
    fun `title tag match is case insensitive and collapses whitespace`() {
        assertEquals(
            "My App",
            deriveArtifactTitle("html", "<HTML><head><TITLE>\n   My   App \n</TITLE></head></HTML>"),
        )
    }

    @Test
    fun `missing title yields empty string`() {
        assertEquals("", deriveArtifactTitle("svg", "<svg width=\"10\"></svg>"))
        assertEquals("", deriveArtifactTitle("html", ""))
    }

    @Test
    fun `long titles are capped at eighty chars`() {
        val title = deriveArtifactTitle("html", "<title>${"a".repeat(200)}</title>")
        assertEquals(80, title.length)
    }

    @Test
    fun `sha256 matches the standard vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc"),
        )
    }

    @Test
    fun `sha256 is stable for document-sized input`() {
        val doc = "<html><title>x</title>${"y".repeat(10_000)}</html>"
        assertEquals(sha256Hex(doc), sha256Hex(doc))
        assertEquals(64, sha256Hex(doc).length)
    }
}

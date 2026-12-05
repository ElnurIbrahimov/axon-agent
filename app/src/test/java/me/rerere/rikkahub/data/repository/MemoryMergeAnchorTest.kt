package me.rerere.rikkahub.data.repository

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4.8 - a shorter paraphrase may only be appended to a stored memory when
 * it shares the same subject/attribute anchor. Pure novelty (>= 2 unseen tokens) used to blend
 * different subjects into one compound fact.
 */
class MemoryMergeAnchorTest {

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

    @Test
    fun `same-subject paraphrase shares an anchor`() {
        assertTrue(
            sharesMergeAnchor(
                "Lives in Baku and works remotely",
                "Baku is rainy in winter",
            ),
        )
        assertTrue(
            sharesMergeAnchor(
                "Dog is brown",
                "brown after six months",
            ),
        )
    }

    @Test
    fun `different-subject compound facts do not merge`() {
        assertFalse(
            "brother fact must not be blended into the dog row",
            sharesMergeAnchor(
                "Dog is brown",
                "Brother Ali lives in Baku",
            ),
        )
        assertFalse(
            sharesMergeAnchor(
                "Prefers tea",
                "Sister moved to Istanbul",
            ),
        )
    }

    @Test
    fun `empty sides fail safe`() {
        assertTrue("an empty stored row cannot block the append", sharesMergeAnchor("", "new fact"))
        assertFalse(sharesMergeAnchor("stored fact", "  "))
    }

    @Test
    fun `merge path requires the anchor`() {
        val repo = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(repo.contains("internal fun sharesMergeAnchor("))
        assertTrue(
            "novelty alone must not append",
            repo.contains("if (novel >= 2 && sharesMergeAnchor(target.content, content))"),
        )
        assertTrue(!repo.contains("if (novel >= 2) {"))
        // 2026-10-22 ten-lens L04-1 - the REPLACE branch used to overwrite the stored text on
        // cosine alone, so a high-similarity different-subject fact silently replaced it.
        assertTrue(
            "replacing the stored text must also require the subject anchor",
            repo.contains("if (!sharesMergeAnchor(target.content, content)) return@withContext null"),
        )
    }
}

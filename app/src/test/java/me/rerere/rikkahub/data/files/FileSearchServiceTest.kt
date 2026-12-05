package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round - JVM coverage for [FileSearchService]: case-insensitive substring,
 * glob queries, recursion, hidden-entry skipping, limit/visit-cap bounds, ordering.
 */
class FileSearchServiceTest {

    private fun tempRoot(): File = Files.createTempDirectory("file-search-test").toFile()

    private fun file(dir: File, name: String, content: String = "x"): File =
        File(dir, name).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    @Test
    fun `substring match is case-insensitive`() {
        val root = tempRoot()
        file(root, "Report-Q3.pdf")
        file(root, "notes.txt")
        assertEquals(listOf("Report-Q3.pdf"), FileSearchService.search("report", listOf(root)).map { it.name })
        assertTrue(FileSearchService.search("REPORT", listOf(root)).isNotEmpty())
    }

    @Test
    fun `glob query matches names`() {
        val root = tempRoot()
        file(root, "a.txt")
        file(root, "b.txt")
        file(root, "c.pdf")
        assertEquals(
            setOf("a.txt", "b.txt"),
            FileSearchService.search("*.txt", listOf(root)).map { it.name }.toSet(),
        )
    }

    @Test
    fun `recurses into subdirectories and skips hidden entries`() {
        val root = tempRoot()
        file(root, "docs/invoice.txt")
        file(root, ".hidden.txt")
        file(root, ".secret/shadow.txt")
        assertEquals(listOf("invoice.txt"), FileSearchService.search("invoice", listOf(root)).map { it.name })
        assertTrue(FileSearchService.search("shadow", listOf(root)).isEmpty())
        assertTrue(FileSearchService.search("hidden", listOf(root)).isEmpty())
    }

    @Test
    fun `limit caps results and prefix hits sort first`() {
        val root = tempRoot()
        file(root, "report-final.txt")
        file(root, "my-report.txt")
        val hits = FileSearchService.search("report", listOf(root), limit = 1)
        assertEquals(1, hits.size)
        assertEquals("report-final.txt", hits.first().name)
    }

    @Test
    fun `visit cap bounds traversal`() {
        val root = tempRoot()
        repeat(10) { i -> file(root, "hit-$i.txt") }
        val hits = FileSearchService.search("hit-", listOf(root), limit = 50, visitCap = 3)
        assertEquals(3, hits.size)
    }

    @Test
    fun `blank query returns nothing`() {
        val root = tempRoot()
        file(root, "a.txt")
        assertTrue(FileSearchService.search("   ", listOf(root)).isEmpty())
    }
}

package me.rerere.rikkahub.data.db.fts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.1.6 - the FTS query path must survive a build where the native
 * `jieba_query`/`simple_snippet` extensions did not load. These tests cover the pure
 * fallback helpers and pin the wiring (probe before the native call, LIKE scan with the
 * same assistant/incognito filters, Kotlin snippet).
 */
class MessageFtsFallbackTest {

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
    fun `like patterns are escaped so user text matches literally`() {
        assertEquals("100\\% done", escapeLikePattern("100% done"))
        assertEquals("a\\_b", escapeLikePattern("a_b"))
        assertEquals("back\\\\slash", escapeLikePattern("back\\slash"))
        assertEquals("plain query", escapeLikePattern("plain query"))
    }

    @Test
    fun `lexical snippets bracket the first hit with context`() {
        val text = "The quick brown fox jumps over the lazy dog and keeps running"
        val snippet = lexicalSnippet(text, "brown fox")
        assertTrue("brackets the match", snippet.contains("[brown]"))
        assertTrue("keeps following words", snippet.contains("jumps over"))
        assertTrue("leading context", snippet.startsWith("The quick"))
        assertTrue("no leading ellipsis at the start", !snippet.startsWith("..."))
    }

    @Test
    fun `lexical snippets add ellipses and are case insensitive`() {
        val text = "x".repeat(120) + " Secret Token " + "y".repeat(120)
        val snippet = lexicalSnippet(text, "secret", radius = 10)
        assertTrue(snippet.startsWith("..."))
        assertTrue(snippet.endsWith("..."))
        assertTrue(snippet.contains("[Secret]"))
    }

    @Test
    fun `lexical snippets handle no-match and empty input`() {
        assertEquals("", lexicalSnippet("", "anything"))
        val noMatch = lexicalSnippet("abcdefghij", "zzz")
        assertTrue(noMatch.isNotEmpty())
        assertTrue("a no-match snippet is a bounded prefix", noMatch.length <= 60)
        val blankKeyword = lexicalSnippet("some text", "   ")
        assertTrue("blank keyword degrades to a prefix", blankKeyword.length <= 60)
    }

    @Test
    fun `the native functions are probed before the query path uses them`() {
        val source = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/db/fts/MessageFtsManager.kt",
        ).readText().replace("\r\n", "\n")
        val searchFunction = source.substringAfter("suspend fun search(").substringBefore("private fun nativeSearch(")
        assertTrue("search probes the extension first", searchFunction.contains("nativeSearchFunctionsAvailable()"))
        assertTrue("native path is guarded", searchFunction.contains("nativeSearch(keyword, sort, assistantId)"))
        assertTrue("lexical fallback exists", searchFunction.contains("lexicalSearch(keyword, assistantId)"))
        assertTrue("native failures fall back instead of crashing", searchFunction.contains("getOrElse"))

        val nativeFunction = source.substringAfter("private fun nativeSearch(").substringBefore("private fun lexicalSearch(")
        assertTrue(nativeFunction.contains("jieba_query(?)"))
        assertTrue(nativeFunction.contains("simple_snippet("))
        val lexicalFunction = source.substringAfter("private fun lexicalSearch(").substringBefore("    /**\n     * SOTA round - every indexed row")
        assertTrue("fallback matches literally", lexicalFunction.contains("LIKE ? ESCAPE '\\'"))
        assertFalseText("fallback must not call the native functions", lexicalFunction.contains("jieba_query("))
        assertFalseText("fallback must not call the native functions", lexicalFunction.contains("simple_snippet("))
        assertTrue("fallback keeps the incognito exclusion", lexicalFunction.contains("ephemeral.is_ephemeral = 1"))
        assertTrue("fallback keeps the assistant filter", lexicalFunction.contains("conversation.assistant_id = ?"))
        assertTrue("fallback computes its snippet in Kotlin", lexicalFunction.contains("lexicalSnippet("))
    }

    private fun assertFalseText(message: String, condition: Boolean) {
        assertTrue(message, !condition)
    }
}

package me.rerere.ai.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.3.1 - cumulative dialects replace on a complete re-send; fragment
 * dialects keep appending while the concatenation stays valid JSON.
 */
class ToolArgsReplaceTest {

    private val json = Json { isLenient = false }

    @Test
    fun `complete previous plus complete incoming is a cumulative re-send`() {
        assertTrue(shouldReplaceToolArgs("""{"city":"Baku"}""", """{"city":"Ganja","days":2}""", json))
        assertTrue(shouldReplaceToolArgs("{}", """{"x":1}""", json))
    }

    @Test
    fun `a mid-stream restart is repaired by the complete re-send`() {
        // The first chunk was already partial, so appending the complete object would corrupt
        // the call (`{"q":{"q":"cats"}`); the complete payload supersedes the fragment.
        assertTrue(shouldReplaceToolArgs("""{"q":""", """{"q":"cats"}""", json))
        assertTrue(shouldReplaceToolArgs("""{"a":1""", """{"x":1}""", json))
    }

    @Test
    fun `fragments that concatenate into valid JSON keep appending`() {
        // `{"a":` + `1}` is the standard fragment dialect: the incoming piece is NOT a
        // standalone object, so it never takes the replace path.
        assertFalse(shouldReplaceToolArgs("""{"a":""", "1}", json))
        // Scalar/string fragments never replace.
        assertFalse(shouldReplaceToolArgs("""{"x":1""", "5", json))
        assertFalse(shouldReplaceToolArgs("""{"x":1""", "\"text\"", json))
    }

    @Test
    fun `degenerate inputs do not replace`() {
        assertFalse(shouldReplaceToolArgs("", """{"x":1}""", json))
        assertFalse(shouldReplaceToolArgs("""{"x":1}""", "", json))
    }

    @Test
    fun `an identical complete re-send replaces, keeping one valid object`() {
        // Two identical parallel calls without ids arrive as the same object twice: appending
        // made {"x":1}{"x":1}, which no tool can parse.
        assertTrue(shouldReplaceToolArgs("""{"x":1}""", """{"x":1}""", json))
        assertFalse(shouldReplaceToolArgs("5", "5", json))
    }
}

package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Truth table for the shared trigger-mention finder behind "/" and "@" completions. */
class CompletionMentionsTest {

    @Test
    fun `at-mention at word boundaries`() {
        val atEnd = findMention("hello @", 7, '@')
        assertEquals("", atEnd!!.query)
        assertEquals(TextRange(6, 7), atEnd.range)

        val withQuery = findMention("hello @foo", 10, '@')
        assertEquals("foo", withQuery!!.query)

        val start = findMention("@foo", 4, '@')
        assertEquals("foo", start!!.query)
    }

    @Test
    fun `no trigger mid-word or after whitespace in the query`() {
        assertNull(findMention("hello@foo", 9, '@'))
        assertNull(findMention("hello @foo bar", 13, '@'))
        assertNull(findMention("plain text", 10, '@'))
    }

    @Test
    fun `slash only triggers on word starts so urls never do`() {
        val slash = findMention("hello /sn", 9, '/')
        assertEquals("sn", slash!!.query)
        // "http://x" - the slashes follow ':' and '/', neither is a boundary.
        assertNull(findMention("http://x", 8, '/'))
    }

    @Test
    fun `cursor bounds are safe`() {
        assertNull(findMention("abc", -1, '@'))
        assertNull(findMention("abc", 99, '@'))
    }
}

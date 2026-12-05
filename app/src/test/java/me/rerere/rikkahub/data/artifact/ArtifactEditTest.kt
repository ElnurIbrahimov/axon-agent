package me.rerere.rikkahub.data.artifact

import me.rerere.rikkahub.data.repository.planRevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Editing part of an artifact with AI: the request, reading the reply, and what may be kept. */
class ArtifactEditTest {

    private val page = "<!doctype html><html><head><title>Plan</title></head><body><h1>Trip</h1></body></html>"

    @Test
    fun `the request names the part to change, or the whole`() {
        val part = buildEditPrompt("html", page, "Trip", "make the heading blue")
        assertTrue(part.contains("only to the part"))
        assertTrue(part.contains("Selected text (as shown on screen):\n<<<\nTrip\n>>>"))
        assertTrue(part.contains("make the heading blue"))

        val whole = buildEditPrompt("html", page, "  ", "darker theme")
        assertTrue(whole.contains("as a whole"))
        assertFalse(whole.contains("Selected text"))
    }

    @Test
    fun `the document is taken out of fences and trailing words`() {
        assertEquals(page, extractRevisedDocument("Here you go:\n```html\n$page\n```\nEnjoy!"))
        assertEquals(page, extractRevisedDocument("  $page \n"))
        // With several fenced blocks, the largest is the document.
        assertEquals("<svg></svg>", extractRevisedDocument("```\nx\n```\n```svg\n<svg></svg>\n```"))
    }

    @Test
    fun `a revision is kept only when it is whole, new and the same kind`() {
        assertEquals(RevisionCheck.Ok, validateRevision("html", page, page.replace("Trip", "Journey")))
        assertEquals(RevisionCheck.Empty, validateRevision("html", page, "  "))
        assertEquals(RevisionCheck.Unchanged, validateRevision("html", page, " $page "))
        assertEquals(RevisionCheck.Truncated, validateRevision("html", page, "<html><body>half"))
        assertEquals(RevisionCheck.KindChanged, validateRevision("svg", "<svg></svg>", "<html><body>x</body></html>"))
        assertEquals(RevisionCheck.Truncated, validateRevision("svg", "<svg></svg>", "<svg><rect/>"))
        assertEquals(RevisionCheck.TooLong, validateRevision("html", page, "<html>" + "a".repeat(MAX_REVISION_CHARS) + "</html>"))
    }

    @Test
    fun `changed lines are counted both ways`() {
        assertEquals(1 to 1, lineDiff("a\nb\nc", "a\nB\nc"))
        assertEquals(2 to 0, lineDiff("a", "a\nb\nc"))
        assertEquals(0 to 0, lineDiff("a\nb", "a\nb"))
    }

    @Test
    fun `identical content makes no new version`() {
        assertFalse(planRevision("h1", "h1"))
        assertTrue(planRevision("h1", "h2"))
    }
}

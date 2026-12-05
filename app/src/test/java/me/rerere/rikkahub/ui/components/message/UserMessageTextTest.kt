package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Test

/** U8f - what the owner typed reads as typed; only fenced code becomes a code block. */
class UserMessageTextTest {

    @Test
    fun `words stay as typed and fences become code`() {
        val typed = "Fix *this* please:\n# not a heading\n```kotlin\nval x = 1\n\nprintln(x)\n```\nthanks"
        assertEquals(
            listOf(
                TypedPiece.Words("Fix *this* please:\n# not a heading"),
                TypedPiece.Code("kotlin", "val x = 1\n\nprintln(x)"),
                TypedPiece.Words("thanks"),
            ),
            typedPieces(typed),
        )
    }

    @Test
    fun `an unclosed fence runs to the end, and plain text is one piece`() {
        assertEquals(listOf(TypedPiece.Words("hi"), TypedPiece.Code("", "a\nb")), typedPieces("hi\n```\na\nb"))
        assertEquals(listOf(TypedPiece.Words("1. one\n2. two")), typedPieces("1. one\n2. two"))
    }
}

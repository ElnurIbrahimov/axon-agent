package me.rerere.rikkahub.service

import java.io.File
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ten-lens 08-P2 - error cards are scoped to the open conversation. */
class ErrorScopeTest {

    @Test
    fun `only the open conversation's errors (plus app-level ones) are visible`() {
        val open = Uuid.random()
        val other = Uuid.random()
        val mine = ChatError(error = RuntimeException("mine"), conversationId = open)
        val theirs = ChatError(error = RuntimeException("theirs"), conversationId = other)
        val appLevel = ChatError(error = RuntimeException("app"))

        val visible = visibleErrorsFor(listOf(mine, theirs, appLevel), open)
        assertEquals(listOf(mine, appLevel), visible)
    }

    @Test
    fun `the view model and the card respect the scoped surface`() {
        val vm = File("src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("visibleErrorsFor(list, _conversationId)"))
        val card = File("src/main/java/me/rerere/rikkahub/ui/components/ui/ErrorCard.kt").readText().replace("\r\n", "\n")
        assertTrue("conversation errors hold until dismissed", card.contains("if (error.conversationId == null)"))
        assertTrue(
            "copy includes the attempted-models title",
            card.contains("error.title?.takeIf { it.isNotBlank() }?.let { appendLine(it) }"),
        )
    }
}

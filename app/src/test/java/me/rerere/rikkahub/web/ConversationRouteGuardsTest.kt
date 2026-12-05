package me.rerere.rikkahub.web

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 01-P2 - the web message-delete route refuses while a generation is in flight
 * (409 "generation_in_progress"): mid-stream the generation owns the message list and a
 * positional merge scrambles the conversation. Source-pinned: the routes bind the concrete
 * ChatService, which is not JVM-fakeable in this module.
 */
class ConversationRouteGuardsTest {

    @Test
    fun `message delete refuses while the conversation is generating`() {
        val src = File("src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt").readText().replace("\r\n", "\n")
        val route = src
            .substringAfter("delete(\"/{id}/messages/{messageId}\")")
            .substringBefore("chatService.deleteMessage(uuid, messageId)")
        assertTrue(
            "the route must check the generation state before deleting",
            route.contains("getGenerationJobStateFlow(uuid).first() != null"),
        )
        assertTrue("and answer 409", route.contains("HttpStatusCode.Conflict"))
        assertTrue(src.contains("\"generation_in_progress\""))
    }
}

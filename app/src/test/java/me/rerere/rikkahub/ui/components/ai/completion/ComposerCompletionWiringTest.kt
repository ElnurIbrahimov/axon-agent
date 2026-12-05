package me.rerere.rikkahub.ui.components.ai.completion

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring pins for SOTA plan 4.2: the "/" quick-message provider is chained inside
 * ChatInput, the "@" conversation provider is built in ChatPage, and both use the shared
 * mention finder with their triggers.
 */
class ComposerCompletionWiringTest {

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
    fun `quick message provider is chained slash-triggered`() {
        val provider = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/ai/completion/QuickMessageCompletionProvider.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(provider.contains("findMention(context.text, context.cursor, '/')"))
        assertTrue(provider.contains("insertText = message.content"))

        val input = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(input.contains("QuickMessageCompletionProvider(quickMessages)"))
        assertTrue(input.contains("completionProviders = allCompletionProviders"))
    }

    @Test
    fun `conversation provider is built in chat page and at-triggered`() {
        val provider = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/ai/completion/ConversationCompletionProvider.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(provider.contains("findMention(context.text, context.cursor, '@')"))
        assertTrue(provider.contains("searchConversationsByTitle(query, assistantId)"))
        assertTrue(provider.contains("getRecentConversationsOfAssistant(assistantId, 8)"))
        assertTrue(provider.contains("insertText = \"@[\$title] \""))

        val page = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(page.contains("ConversationCompletionProvider(conversationDao, assistant.id.toString())"))
    }
}

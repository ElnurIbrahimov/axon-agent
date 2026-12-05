package me.rerere.rikkahub.ui

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * audit/2026-10-29 9.6 - artifacts were saved with no `conversationId`.
 *
 * `ArtifactRepository.save` takes `conversationId: String? = null`, and all three UI call sites
 * omitted it, so every saved artifact was unattributable. The per-conversation query
 * (`listForConversation`) therefore returned an empty list forever: the feature existed, the index
 * existed, the UI existed, and nothing was ever in it.
 *
 * The pin is deliberately a scan of the UI source rather than three assertions on three lines: the
 * defect is "a save site forgot the argument", and the next save site added must not repeat it.
 */
class ArtifactConversationWiringTest {

    private fun repoRoot(): File = generateSequence(File(".").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").exists() || File(it, "app/build.gradle.kts").exists() }

    /** Every `.save(` call under `ui/` with its argument text, matched by paren depth. */
    private fun artifactSaveCalls(): List<Pair<String, String>> {
        val ui = File(repoRoot(), "app/src/main/java/me/rerere/rikkahub/ui")
        val calls = mutableListOf<Pair<String, String>>()
        ui.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText().replace("\r\n", "\n")
            var index = text.indexOf(".save(")
            while (index >= 0) {
                val open = index + ".save".length
                var depth = 0
                var end = open
                while (end < text.length) {
                    when (text[end]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) break
                        }
                    }
                    end++
                }
                val args = text.substring(open, end)
                // Only artifact saves: the repository call takes kind/content/source.
                if (args.contains("content =")) {
                    calls += file.name to args
                }
                index = text.indexOf(".save(", index + 1)
            }
        }
        return calls
    }

    @Test
    fun `every artifact save in the ui names its conversation`() {
        val calls = artifactSaveCalls()
        assertTrue("the scan must find the save sites at all", calls.size >= 2)
        val missing = calls.filterNot { (_, args) -> args.contains("conversationId =") }
        assertTrue(
            "artifact saves without a conversationId are invisible in the chat's own list: " +
                missing.joinToString { (file, args) -> "$file(${args.take(60)}...)" },
            missing.isEmpty(),
        )
    }

    @Test
    fun `the chat screen provides the conversation id`() {
        val page = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue(
            "ChatPage must provide LocalConversationId, or every save reads null",
            page.contains("LocalConversationId provides conversation.id.toString()"),
        )
    }

    @Test
    fun `the local defaults to null outside a chat`() {
        val local = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/context/NavContext.kt")
        assertTrue(
            "a screen that is not a chat must not inherit some other conversation's id",
            local.contains("val LocalConversationId = compositionLocalOf<String?> { null }"),
        )
    }
}

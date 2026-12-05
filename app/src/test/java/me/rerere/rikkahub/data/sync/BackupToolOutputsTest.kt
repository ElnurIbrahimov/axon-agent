package me.rerere.rikkahub.data.sync

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A long tool result is cut in the chat and its full text saved under tool_outputs/, which the
 * chat then points to ("Full output saved to: /tool_outputs/<id>.txt"). Backups never carried the
 * folder, so after a restore every such pointer in the history was dead. The folder is archived
 * now - except outputs only incognito chats point to.
 */
class BackupToolOutputsTest {

    private fun row(text: String): String =
        JsonInstant.encodeToString(listOf(UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.Text(text)))))

    @Test
    fun `tool outputs ride the archive and restore`() {
        assertTrue(isAttachment("tool_outputs/call_123.txt"))
    }

    @Test
    fun `outputs only an incognito chat points to are left out`() {
        val skipped = incognitoOnlyFiles(
            incognitoRows = sequenceOf(row("Full output saved to: /tool_outputs/secret.txt")),
            otherRows = sequenceOf(row("Full output saved to: /tool_outputs/shared.txt")),
        )
        assertEquals(setOf("tool_outputs/secret.txt"), skipped)
    }
}

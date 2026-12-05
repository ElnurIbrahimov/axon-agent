package me.rerere.rikkahub.data.sync

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Incognito conversations are scrubbed from the database copy in a backup, but "include files"
 * archived every upload and image, so the pictures and documents attached in incognito chats
 * still went into the archive.
 */
class BackupIncognitoFilesTest {

    /** One message_node.messages value, in the format the app stores. */
    private fun row(vararg urls: String): String = JsonInstant.encodeToString(
        listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = urls.map { UIMessagePart.Image(url = it) } + UIMessagePart.Text("hello"),
            ),
        ),
    )

    @Test
    fun `files only incognito chats use are left out`() {
        val skipped = incognitoOnlyFiles(
            incognitoRows = sequenceOf(row("file:///data/files/upload/secret.png", "file:///data/files/upload/shared.png")),
            otherRows = sequenceOf(row("file:///data/files/upload/shared.png", "https://example.com/remote.png")),
        )
        // A file a normal chat also uses stays in the backup.
        assertEquals(setOf("/data/files/upload/secret.png"), skipped)
    }
}

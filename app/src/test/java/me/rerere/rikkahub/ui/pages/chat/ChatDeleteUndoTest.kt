package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

/** A chat brought back from "Recently deleted" while its Undo still shows cannot be put back twice. */
class ChatDeleteUndoTest {

    @Test
    fun `restoring the chat from Recently deleted ends its Undo`() {
        val deleted = Conversation.ofId(Uuid.random())
        assertNull(undoAfterBinRestore(deleted, restoredId = deleted.id))
    }

    @Test
    fun `restoring another chat keeps the Undo`() {
        val deleted = Conversation.ofId(Uuid.random())
        assertSame(deleted, undoAfterBinRestore(deleted, restoredId = Uuid.random()))
        assertNull(undoAfterBinRestore(null, restoredId = deleted.id))
    }
}

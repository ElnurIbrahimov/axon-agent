package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Test

/** Deleting a chat says where it goes: Recently deleted for a normal chat, nowhere for an incognito one. */
class ChatDeleteWordingTest {

    @Test
    fun `an incognito chat's delete does not promise Recently deleted`() {
        assertEquals(R.string.chat_drawer_delete_confirm_incognito, chatDeleteConfirmRes(incognito = true))
        assertEquals(R.string.chat_drawer_chat_deleted, chatDeletedRes(incognito = true))
    }

    @Test
    fun `a chat that goes to the bin keeps its wording`() {
        assertEquals(R.string.chat_drawer_delete_confirm, chatDeleteConfirmRes(incognito = false))
        assertEquals(R.string.chat_drawer_conversation_deleted, chatDeletedRes(incognito = false))
    }
}

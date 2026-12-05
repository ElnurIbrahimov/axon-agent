package me.rerere.rikkahub.ui.context

import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A drawer pick, New chat or a room switch takes the open chat's place instead of piling chats
 * up behind Back; the same chat again changes nothing, and a chat is never listed twice.
 */
class NavigatorChatSwitchTest {

    private fun chat(id: String, text: String? = null) = Screen.Chat(id = id, text = text)

    private fun switch(to: Screen.Chat, vararg stack: NavKey): List<NavKey> {
        val backStack = stack.toMutableList()
        Navigator(backStack).switchChat(to)
        return backStack
    }

    @Test
    fun `a drawer pick replaces the open chat`() {
        assertEquals(listOf<NavKey>(chat("b")), switch(chat("b"), chat("a")))
        assertEquals(
            listOf<NavKey>(Screen.Setting, chat("b")),
            switch(chat("b"), Screen.Setting, chat("a")),
        )
    }

    @Test
    fun `the same chat again is a no-op`() {
        val open = Screen.Chat(id = "a", nodeId = "n1")
        assertEquals(listOf<NavKey>(Screen.Setting, open), switch(chat("a"), Screen.Setting, open))
        // A prefilled draft for the open chat is not dropped: it takes the top's place.
        assertEquals(listOf<NavKey>(chat("a", text = "aGk=")), switch(chat("a", text = "aGk="), chat("a")))
    }

    @Test
    fun `a chat lower in the stack is not listed twice`() {
        assertEquals(
            listOf<NavKey>(Screen.Setting, chat("b")),
            switch(chat("b"), chat("b"), Screen.Setting, chat("a")),
        )
    }

    @Test
    fun `from a non-chat screen it pushes`() {
        assertEquals(
            listOf<NavKey>(chat("a"), Screen.Setting, chat("b")),
            switch(chat("b"), chat("a"), Screen.Setting),
        )
        assertEquals(listOf<NavKey>(chat("b")), switch(chat("b")))
    }

    private fun dropDeleted(id: String, next: Screen.Chat?, vararg stack: NavKey): List<NavKey> {
        val backStack = stack.toMutableList()
        Navigator(backStack).dropDeletedChat(id, next)
        return backStack
    }

    @Test
    fun `deleting the open chat replaces it and removes its other entries`() {
        assertEquals(
            listOf<NavKey>(Screen.Setting, chat("new")),
            dropDeleted("a", chat("new"), chat("a"), Screen.Setting, Screen.Chat(id = "a", nodeId = "n1")),
        )
        assertEquals(listOf<NavKey>(chat("new")), dropDeleted("a", chat("new"), chat("a")))
    }

    @Test
    fun `deleting a chat lower down only removes its entries`() {
        assertEquals(
            listOf<NavKey>(Screen.Setting, chat("b")),
            dropDeleted("a", chat("new"), chat("a"), Screen.Setting, chat("a"), chat("b")),
        )
        assertEquals(listOf<NavKey>(chat("b")), dropDeleted("a", chat("new"), chat("b")))
    }
}

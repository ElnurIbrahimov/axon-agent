package me.rerere.rikkahub.ui.context

import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.utils.encodeRouteText
import me.rerere.rikkahub.utils.openSharedInChat
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C3 - leaving an aside for its room: back to the room when it is right below, else the room takes
 * the aside's place. Never a second copy of the room, never an aside left with no way back.
 */
class NavigatorLeaveTest {

    private fun chat(id: String, nodeId: String? = null) = Screen.Chat(id = id, nodeId = nodeId)

    private fun leave(vararg stack: NavKey): List<NavKey> {
        val backStack = stack.toMutableList()
        Navigator(backStack).leaveTo(chat("room")) { (it as? Screen.Chat)?.id == "room" }
        return backStack
    }

    @Test
    fun `back to the room right below`() {
        assertEquals(listOf<NavKey>(chat("room")), leave(chat("room"), chat("aside")))
    }

    @Test
    fun `the room opened at a message is the same room`() {
        assertEquals(listOf<NavKey>(chat("room", nodeId = "n1")), leave(chat("room", nodeId = "n1"), chat("aside")))
    }

    @Test
    fun `an aside alone on the stack is replaced by its room, not trapped`() {
        assertEquals(listOf<NavKey>(chat("room")), leave(chat("aside")))
    }

    @Test
    fun `opened from somewhere else, the room takes the aside's place`() {
        assertEquals(listOf<NavKey>(chat("search"), chat("room")), leave(chat("search"), chat("aside")))
    }

    @Test
    fun `an empty stack gets the room`() {
        assertEquals(listOf<NavKey>(chat("room")), leave())
    }

    private val shared = Uuid.parse("aaaaaaaa-0000-0000-0000-00000000000a")

    @Test
    fun `a chat opened from the share screen takes its place, so Back skips the picker`() {
        val backStack = mutableListOf<NavKey>(chat("earlier"), Screen.ShareHandler("hello"))
        val navigator = Navigator(backStack)
        openSharedInChat(navigator, initText = "hello", initFiles = emptyList(), chatId = shared)
        assertEquals(listOf<NavKey>(chat("earlier"), Screen.Chat(id = shared.toString(), text = encodeRouteText("hello"))), backStack)
        navigator.popBackStack()
        assertEquals("Back lands on the earlier chat, not on Select an assistant", listOf<NavKey>(chat("earlier")), backStack)
    }

    @Test
    fun `shared from outside the app, the chat is the only screen`() {
        val backStack = mutableListOf<NavKey>(Screen.ShareHandler("hello"))
        openSharedInChat(Navigator(backStack), initText = "hello", initFiles = emptyList(), chatId = shared)
        assertEquals(listOf<NavKey>(Screen.Chat(id = shared.toString(), text = encodeRouteText("hello"))), backStack)
    }
}

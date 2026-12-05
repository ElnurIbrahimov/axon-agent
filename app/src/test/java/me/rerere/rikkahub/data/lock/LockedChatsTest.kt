package me.rerere.rikkahub.data.lock

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.bubble.isBubbleChat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Locked chats: the set, the session, and the bubble staying away. */
class LockedChatsTest {

    @After
    fun reset() {
        LockedChats.replace(emptySet())
        LockSession.lock()
    }

    @Test
    fun `locking adds a chat once, unlocking removes it`() {
        assertEquals(listOf("a", "b"), toggledLocks(listOf("a"), "b", locked = true))
        assertEquals(listOf("a", "b"), toggledLocks(listOf("a", "b"), "b", locked = true))
        assertEquals(listOf("a"), toggledLocks(listOf("a", "b"), "b", locked = false))
        assertEquals(emptyList<String>(), toggledLocks(emptyList(), "x", locked = false))
    }

    @Test
    fun `a locked chat gets no reply bubble`() {
        val id = Uuid.random()
        val chat = Conversation.ofId(id).copy(title = "Trip plan")
        assertTrue(isBubbleChat(headless = false, conversation = chat))

        LockedChats.replace(setOf(id.toString()))
        assertTrue(LockedChats.isLocked(id.toString()))
        assertFalse(isBubbleChat(headless = false, conversation = chat))
    }

    @Test
    fun `the session starts locked and locks again`() {
        assertFalse(LockSession.unlocked.value)
        LockSession.unlock()
        assertTrue(LockSession.unlocked.value)
        LockSession.lock()
        assertFalse(LockSession.unlocked.value)
    }

    @Test
    fun `a cold-start read waits for the stored list`() = runBlocking {
        // Before the stored list was read the set is empty, and the AI's chat tools used to
        // take that as "nothing is locked".
        LockedChats.resetForTest()
        val waiting = async(Dispatchers.Default) { LockedChats.awaitLoaded(timeoutMs = 5_000) }
        delay(100)
        assertFalse("it waits while the list is unknown", waiting.isCompleted)
        LockedChats.replace(setOf("a"))
        assertTrue(waiting.await())
        assertTrue("a loaded list answers at once", LockedChats.awaitLoaded(timeoutMs = 0))
    }

    @Test
    fun `a list that never loads fails closed`() = runBlocking {
        LockedChats.resetForTest()
        assertFalse(LockedChats.loaded.value)
        assertFalse(LockedChats.awaitLoaded(timeoutMs = 50))
    }
}

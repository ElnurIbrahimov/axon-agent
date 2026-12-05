package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Group E carry-over, N21: the nightly journal decides on every Telegram chat bound to a
 * conversation, as isOthersTurn does. A room bridged to his chat (7) and someone else's (42) is
 * someone else's words, whatever order the bindings come back in; his own rooms and chats are his.
 */
class JournalSkipsChatTest {

    private val owner = 7L

    @Test
    fun aRoomBridgedToHisChatAndSomeoneElsesIsLeftOut() {
        assertTrue(journalSkipsChat(listOf(owner, 42L), "Trip room", owner))
        assertTrue(journalSkipsChat(listOf(42L, owner), "Trip room", owner))
    }

    @Test
    fun hisOwnChatsAreJournaled() {
        assertFalse("bound to his chat only", journalSkipsChat(listOf(owner), "Trip room", owner))
        assertFalse("not bound at all", journalSkipsChat(emptyList(), "Trip room", owner))
    }

    @Test
    fun aChatNewLeftBehindIsJudgedByItsTitle() {
        assertTrue(journalSkipsChat(emptyList(), "[Telegram 42]", owner))
        assertFalse(journalSkipsChat(emptyList(), "[Telegram 7]", owner))
    }

    @Test
    fun withNoOwnerChatSetEveryBoundChatIsLeftOut() {
        assertTrue(journalSkipsChat(listOf(owner), "Trip room", null))
    }
}

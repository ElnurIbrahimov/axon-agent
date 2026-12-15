package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The backup browser listed every chat's title, locked ones included. A chat locked now, or locked
 * when the archive was made, shows as "Locked chat" (and stays out of the title search) until he
 * unlocks the locked chats; a lock list that could not be read hides every title.
 */
class BackupBrowserLocksTest {

    private fun item(id: String, locked: Boolean) = BackupBrowser.ConversationItem(
        id = id, title = "Doctor results", assistantId = "a", updateAt = 1, messageCount = 3, exists = false, locked = locked,
    )

    @Test
    fun `locked now or locked in the archive counts as locked`() {
        assertTrue(browserLocked("c1", liveLocked = setOf("c1"), archivedLocked = emptySet()))
        assertTrue("locked when the archive was made, deleted here since", browserLocked("c2", liveLocked = emptySet(), archivedLocked = setOf("c2")))
        assertFalse(browserLocked("c3", liveLocked = setOf("c1"), archivedLocked = setOf("c2")))
        assertTrue("an unread lock list hides everything", browserLocked("c3", liveLocked = null, archivedLocked = emptySet()))
    }

    @Test
    fun `a locked chat's title shows only while the locked chats are open`() {
        assertNull(browsableTitle(item("c1", locked = true), unlocked = false))
        assertEquals("Doctor results", browsableTitle(item("c1", locked = true), unlocked = true))
        assertEquals("Doctor results", browsableTitle(item("c2", locked = false), unlocked = false))
    }
}

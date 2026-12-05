package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ten-lens 01-P1 - semantics of the process-local deleted-conversation ledger. */
class DeletedConversationLedgerTest {

    @Test
    fun `a marked id is reported deleted and unmarked ids are not`() {
        val ledger = DeletedConversationLedger()
        val deleted = Uuid.random()
        val other = Uuid.random()
        ledger.mark(deleted)
        assertTrue(ledger.isDeleted(deleted))
        assertFalse(ledger.isDeleted(other))
    }

    @Test
    fun `clear removes the mark`() {
        val ledger = DeletedConversationLedger()
        val id = Uuid.random()
        ledger.mark(id)
        ledger.clear(id)
        assertFalse(ledger.isDeleted(id))
    }

    @Test
    fun `marking is idempotent`() {
        val ledger = DeletedConversationLedger()
        val id = Uuid.random()
        ledger.mark(id)
        ledger.mark(id)
        assertTrue(ledger.isDeleted(id))
    }
}

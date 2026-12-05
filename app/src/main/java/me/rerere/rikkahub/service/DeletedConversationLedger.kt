package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Process-local ledger of conversations deleted while the service is
 * alive. Stream snapshot writers consult it so a straggler coroutine cannot re-insert
 * a deleted conversation (persistConversationSnapshot's !exists branch resurrected the
 * row within ~500 ms of a delete while the model kept generating and billing).
 *
 * The ledger lives for one process; a restart clears it, which is correct because no
 * in-flight snapshot can outlive the process. In-process restore of a just-deleted
 * conversation is not supported (restores that replace the DB run before writers exist).
 */
internal class DeletedConversationLedger {
    private val ids = ConcurrentHashMap.newKeySet<Uuid>()

    fun mark(id: Uuid) {
        ids.add(id)
    }

    fun isDeleted(id: Uuid): Boolean = ids.contains(id)

    /** Clears the mark; used if a conversation id is ever re-created in-process. */
    fun clear(id: Uuid) {
        ids.remove(id)
    }
}

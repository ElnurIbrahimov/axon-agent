package me.rerere.rikkahub.service.chat

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Chats whose current turn the web companion started or resumed: a message, an edit, a regenerate
 * or an approval sent from the browser. YOLO is the owner's switch on his phone, so it does not
 * reach those turns: they ask as if YOLO were off, and a sub-agent they dispatch inherits no web
 * tools from it. Only what he types or says in the app, or sends on Telegram, clears the mark;
 * a report coming back (a sub-agent, a finished command, a job) keeps it. Kept in memory only:
 * after a restart nothing is marked until the browser acts again.
 */
object WebCompanionTurns {
    private val marked: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    fun mark(conversationId: Uuid) {
        marked.add(conversationId)
    }

    fun clear(conversationId: Uuid) {
        marked.remove(conversationId)
    }

    fun isWebTurn(conversationId: Uuid): Boolean = conversationId in marked
}

package me.rerere.rikkahub.service.chat

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.Job

/**
 * Chats whose current turn the web companion started or resumed: a message, an edit, a regenerate
 * or an approval sent from the browser. YOLO is the owner's switch on his phone, so it does not
 * reach those turns: they ask as if YOLO were off, and a sub-agent they dispatch inherits no web
 * tools from it. Only what he types or says in the app, or sends on Telegram, clears the mark;
 * a report coming back (a sub-agent, a finished command, a job) keeps it. Kept in memory only:
 * after a restart nothing is marked until the browser acts again.
 *
 * The mark is also per turn (B9): a turn that starts while the chat is marked keeps it until it
 * ends ([turnStarted]), so his typing on the phone while a browser turn runs no longer gives
 * that turn's later tool calls YOLO. His own next turn starts without it.
 */
object WebCompanionTurns {
    private val marked: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** The running turns of each chat that started marked. */
    private val running = ConcurrentHashMap<Uuid, MutableSet<Job>>()

    fun mark(conversationId: Uuid) {
        marked.add(conversationId)
    }

    fun clear(conversationId: Uuid) {
        marked.remove(conversationId)
    }

    /** A cancelled job stops counting at once, even while it winds down (a grace period, a slow tool). */
    fun isWebTurn(conversationId: Uuid): Boolean =
        conversationId in marked || running[conversationId]?.any { it.isActive } == true

    /**
     * [job] is now the chat's turn (ConversationSession.setJob). Started while the chat is marked,
     * it stays a web turn until it ends, whatever is typed on the phone meanwhile.
     */
    fun turnStarted(conversationId: Uuid, job: Job) {
        if (conversationId !in marked) return
        // compute/computeIfPresent are atomic per chat: an add never lands in a set just dropped.
        running.compute(conversationId) { _, jobs -> (jobs ?: ConcurrentHashMap.newKeySet<Job>()).apply { add(job) } }
        job.invokeOnCompletion {
            running.computeIfPresent(conversationId) { _, jobs ->
                jobs.remove(job)
                jobs.takeIf { it.isNotEmpty() }
            }
        }
    }
}

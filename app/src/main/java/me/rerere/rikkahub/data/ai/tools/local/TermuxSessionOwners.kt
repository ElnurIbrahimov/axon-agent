package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecJobs
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import java.util.concurrent.ConcurrentHashMap

/**
 * A Termux session belongs to the chat that opened it. Another chat, or text injected into one,
 * gets `session_not_found` as if the session did not exist, so it cannot type into an ssh login
 * opened elsewhere; and deleting a chat ends its sessions. The session tools only touch Axon's
 * own `rk_` sessions, never the user's.
 *
 * The owner is the conversation on the session's job record. An incognito chat keeps no record,
 * so its sessions are remembered here for the life of the process.
 */
internal object TermuxSessionOwners {
    private val incognito = ConcurrentHashMap<String, String>()

    fun rememberIncognito(session: String, conversationId: String?) {
        if (conversationId != null) incognito[session] = conversationId
    }

    fun ownerOf(session: String, jobs: List<ExecJob> = ExecJobs.store?.list().orEmpty()): String? =
        jobs.firstOrNull { it.surface == ExecSurface.TERMUX_SESSION && it.handle == session }?.conversationId
            ?: incognito[session]

    /** What [TmuxOps.sessionName] makes. tmux also takes a prefix, a pattern or `name:window`. */
    private val NAME = Regex("rk_[A-Za-z0-9_]{1,40}")

    /**
     * Whether [caller] may drive [session]: an exact session name this chat owns. tmux matches
     * `-t` by prefix and pattern too, so a name with no owner on record (`rk_ssh`, an incognito
     * session from before a restart) is refused rather than resolved by tmux to another chat's.
     * A caller with no conversation (a direct cron run, a workflow) is not judged.
     */
    fun mayUse(session: String, caller: String?, jobs: List<ExecJob> = ExecJobs.store?.list().orEmpty()): Boolean {
        if (!NAME.matches(session)) return false
        if (caller == null) return true
        return ownerOf(session, jobs) == caller
    }

    fun notFound(session: String) = sessionErrorEnvelope(
        "session_not_found",
        "No session '$session' in this chat. termux_session_list shows this chat's sessions; termux_session_start opens one.",
    )

    /** The live sessions [conversationId] opened; read before its records are dropped. */
    fun sessionsOf(conversationId: String, jobs: List<ExecJob> = ExecJobs.store?.list().orEmpty()): List<String> =
        (
            jobs.filter {
                it.conversationId == conversationId && it.surface == ExecSurface.TERMUX_SESSION &&
                    it.status == ExecStatus.RUNNING
            }.mapNotNull { it.handle } +
                incognito.filterValues { it == conversationId }.keys
            ).distinct().filter { it.startsWith("rk_") }

    /** End a deleted chat's sessions. */
    suspend fun killAll(context: Context, sessions: List<String>) {
        for (s in sessions) {
            tmux(context, TmuxOps.killArgv(s))
            termuxLineBuffer.invalidate(s)
            incognito.remove(s)
        }
    }
}

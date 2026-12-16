package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.uuid.Uuid

/**
 * In-memory "Allow for this chat" allow-list. Holds (conversationId, toolName) entries
 * granted by the user clicking "Allow for this chat" on a tool-approval prompt. Resets on:
 *   - /new in Telegram (handleResetCommand calls clearChat)
 *   - Starting a fresh in-app chat (ChatService can call clearChat on new conversation)
 *   - App process restart (this object is process-local)
 *
 * A grant for a shell tool ([ToolApprovalDefaults.TASK_SCOPED_GRANTS]) is narrower: it covers one
 * task. It ends when the task does ([endTurn], called once nothing waits for an answer) and after
 * [SHELL_GRANT_IDLE_MS] without use. One tap used to let every later command in the chat run
 * unseen until the app restarted, including commands steered hours later by a web page.
 *
 * Persistent "Always Allow" grants live in [ToolApprovalPreferences] (DataStore-backed) and
 * are queried separately so the user can revoke them from Settings without losing per-chat
 * grants.
 */
object ToolApprovalAllowList {

    /**
     * [expiresAtMs] null: lasts as long as the chat. A host grant also keeps the call that made it
     * ([origin]) and whether it has been paused for good ([paused], fix round 2).
     */
    private data class Grant(
        val expiresAtMs: Long?,
        val endsWithTurn: Boolean,
        val origin: String? = null,
        val paused: Boolean = false,
    )

    /** A live host grant: the call he granted it on, and whether it is paused for the rest of its life. */
    data class HostGrant(val origin: String, val paused: Boolean)

    const val SHELL_GRANT_IDLE_MS = 15 * 60_000L

    /** A host grant's name in the per-chat map: no tool name has a colon in it. */
    private const val HOST_GRANT_PREFIX = "host:"

    /** Test seam for the idle expiry. */
    internal var clock: () -> Long = System::currentTimeMillis

    private val perChat = java.util.concurrent.ConcurrentHashMap<String, Grant>()

    private val _version = MutableStateFlow(0)

    /** Bumps on every grant, revoke and end of task, so a UI can re-read [hasLiveShellGrant]. */
    val version: StateFlow<Int> = _version.asStateFlow()

    private fun key(conversationId: Uuid, toolName: String) = "${conversationId}::${toolName}"

    private fun isShellTool(toolName: String) = toolName in ToolApprovalDefaults.TASK_SCOPED_GRANTS

    private fun changed() {
        _version.value = _version.value + 1
    }

    /**
     * True iff "Allow for this chat" has been granted for [toolName] in [conversationId] and has
     * not run out. Using a shell grant keeps it alive for another [SHELL_GRANT_IDLE_MS].
     */
    fun isAllowedForChat(conversationId: Uuid, toolName: String): Boolean {
        val key = key(conversationId, toolName)
        val grant = perChat[key] ?: return false
        val expires = grant.expiresAtMs ?: return true
        val now = clock()
        if (now >= expires) {
            perChat.remove(key, grant)
            changed()
            return false
        }
        perChat[key] = grant.copy(expiresAtMs = now + SHELL_GRANT_IDLE_MS)
        return true
    }

    /**
     * RT-T: [isAllowedForChat] without its keep-alive, for a helper reading the grants of the chat
     * that dispatched it. A helper's command never extends his grant; it still ends with his task.
     */
    fun liveForChat(conversationId: Uuid, toolName: String): Boolean {
        val grant = perChat[key(conversationId, toolName)] ?: return false
        val expires = grant.expiresAtMs ?: return true
        return clock() < expires
    }

    /** RT-T: the hosts with a live, unpaused "Allow <host> for this task" in [conversationId]; read-only. */
    fun liveHostGrants(conversationId: Uuid): List<String> {
        val prefix = key(conversationId, HOST_GRANT_PREFIX)
        val now = clock()
        return perChat.entries
            .filter { (key, grant) -> key.startsWith(prefix) && !grant.paused && (grant.expiresAtMs == null || now < grant.expiresAtMs) }
            .map { it.key.removePrefix(prefix) }
    }

    /** Record an "Allow for this chat" grant. */
    fun grantForChat(conversationId: Uuid, toolName: String) {
        perChat[key(conversationId, toolName)] = if (isShellTool(toolName)) {
            Grant(expiresAtMs = clock() + SHELL_GRANT_IDLE_MS, endsWithTurn = true)
        } else {
            Grant(expiresAtMs = null, endsWithTurn = false)
        }
        changed()
    }

    /**
     * C1: "Allow <host> for this task", from his tap on a card for a read of [host]
     * ([ToolApprovalDefaults.hostGrantOffered]). It lasts like a shell grant: until the task ends or
     * [SHELL_GRANT_IDLE_MS] pass unused; [ToolApprovalDefaults.hostGrantCovers] says what it covers.
     * [origin] is the call he granted it on: what happened since then decides whether it still holds.
     * Granting again starts it afresh, unpaused.
     */
    fun grantHostForTask(conversationId: Uuid, host: String, origin: String) {
        perChat[key(conversationId, "$HOST_GRANT_PREFIX$host")] =
            Grant(expiresAtMs = clock() + SHELL_GRANT_IDLE_MS, endsWithTurn = true, origin = origin)
        changed()
    }

    /**
     * The live host grant for [host] in [conversationId], if any. Reading it does not keep it alive
     * (C review m10): only a call it covers does ([touchHostGrant]).
     */
    fun hostGrant(conversationId: Uuid, host: String): HostGrant? {
        val key = key(conversationId, "$HOST_GRANT_PREFIX$host")
        val grant = perChat[key] ?: return null
        val expires = grant.expiresAtMs
        if (expires != null && clock() >= expires) {
            perChat.remove(key, grant)
            changed()
            return null
        }
        return HostGrant(origin = grant.origin ?: return null, paused = grant.paused)
    }

    /** A call [host]'s grant covered ran: it stays alive for another [SHELL_GRANT_IDLE_MS]. */
    fun touchHostGrant(conversationId: Uuid, host: String) {
        isAllowedForChat(conversationId, "$HOST_GRANT_PREFIX$host")
    }

    /** Fix round 2: something since the grant would pause it, so it stays paused until he grants again. */
    fun pauseHostGrant(conversationId: Uuid, host: String) {
        perChat.computeIfPresent(key(conversationId, "$HOST_GRANT_PREFIX$host")) { _, grant -> grant.copy(paused = true) }
        changed()
    }

    /** The task in [conversationId] ended: its shell grants end with it. */
    fun endTurn(conversationId: Uuid) {
        val prefix = "${conversationId}::"
        if (perChat.entries.removeIf { it.key.startsWith(prefix) && it.value.endsWithTurn }) changed()
    }

    /** True while a shell tool may run in [conversationId] without asking. */
    fun hasLiveShellGrant(conversationId: Uuid): Boolean {
        val prefix = "${conversationId}::"
        val now = clock()
        return perChat.entries.any { (key, grant) ->
            key.startsWith(prefix) && grant.endsWithTurn && (grant.expiresAtMs == null || now < grant.expiresAtMs)
        }
    }

    /** Revoke every shell grant in [conversationId]: the "Revoke" on the chat's Termux bar. */
    fun revokeShellGrants(conversationId: Uuid) = endTurn(conversationId)

    /** Drop every per-chat grant for the given conversation. Used by /new and the fresh-
     *  chat reset path so a new conversation starts with a clean slate. */
    fun clearChat(conversationId: Uuid) {
        val prefix = "${conversationId}::"
        if (perChat.keys.removeIf { it.startsWith(prefix) }) changed()
    }

    /** Revoke a single (conversation, tool) grant — without blowing away the rest of the
     *  conversation's allow-list. Used by the in-chat "revoke" affordance so the user can
     *  back out of an accidental "Allow for this chat" tap on a destructive tool without
     *  having to start a new conversation and lose context. */
    fun revokeForChat(conversationId: Uuid, toolName: String) {
        if (perChat.remove(key(conversationId, toolName)) != null) changed()
    }

    /** Snapshot of every grant for [conversationId]. Used by the "what have I allowed?"
     *  UI surface so it can render one row per active grant + a revoke button. */
    fun listForChat(conversationId: Uuid): List<String> {
        val prefix = "${conversationId}::"
        return perChat.keys.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
            .sorted()
            .toList()
    }
}

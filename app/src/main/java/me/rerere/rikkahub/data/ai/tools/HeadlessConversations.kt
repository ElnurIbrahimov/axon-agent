package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val TAG = "HeadlessConversations"
private const val PREFS_NAME = "headless_conversations"
private const val PREFS_KEY = "active_ids"
private const val PREFS_KEY_AUTO_APPROVE = "auto_approve_ids"
private const val PREFS_KEY_OWNER_CHANNEL = "owner_channel_ids"

/**
 * Process-scoped registry of conversation ids that run "headless" — i.e. with no
 * in-app chat UI a user can tap into. Two related-but-distinct concepts live here:
 *
 *  1. **Browser-headless routing** (`isHeadless`) — should browser tools run via
 *     `HeadlessBrowserSessionPool` (no visible Activity) instead of launching the
 *     in-app `BrowserActivity`? Also gates the fast-path router skip in `ChatService`,
 *     and the sub-agent recursion guard. Set via `mark()` or `markOwnerChannel()`.
 *
 *  2. **Auto-approval** (`shouldAutoApprove`) — should side-effecting tools
 *     (termux_run_command, ssh_exec, …) skip the user-approval gate? True only when
 *     the caller has NO approval channel at all (cron / sub-agent / workflow /
 *     skill-tester / external-automation). Set via `mark()` only.
 *
 * The Telegram bot is a deliberate split: it IS browser-headless (the user's phone
 * shouldn't get a popup whenever the LLM browses something), but it is NOT
 * auto-approval — the bot has an inline-keyboard approval flow in TelegramBotService
 * that prompts the user to approve each side-effecting tool. Without the split,
 * marking the bot conv as `mark()` (the original code) silently bypassed the
 * inline-keyboard flow because `isToolAutoApproved` was true via `isHeadless`,
 * and tools auto-fired without ever entering Pending state.
 *
 * The HARDLINE floor still applies to BOTH paths. `HardlineCommandGuard.checkTool`
 * runs BEFORE the auto-approval lookup in `GenerationHandler`, so a cron job's
 * `rm -rf /` is still blocked at the floor regardless of headless mode.
 *
 * Persistence: both sets are written to SharedPreferences so that if the process
 * is killed between mark() and unmark(), the IDs survive. On first call to
 * init(context), the prefs are read back. The startup sweep in AxonApp clears
 * any orphan conversations left by killed workers.
 */
@OptIn(ExperimentalUuidApi::class)
object HeadlessConversations {

    private val ids: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    private val autoApproveIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** The owner's own channels (Telegram): headless, but never a run the startup sweep cleans up. */
    private val ownerChannelIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /**
     * Per-conversation tool grants for headed-in headless runs: after the
     * user approves a parked cron run, the granted tool may execute in that conversation's
     * headless run. Grants are process-lifetime and cleared by [unmark] at run end, so a
     * grant covers exactly the approved resume and nothing after it.
     */
    private val toolGrants: MutableMap<Uuid, MutableSet<String>> = ConcurrentHashMap()
    private val grantedNames: MutableMap<Uuid, MutableSet<String>> = ConcurrentHashMap()
    private val inheritedNames: MutableMap<Uuid, Set<String>> = ConcurrentHashMap()

    /** A job's exact pinned calls (signatures): the only unattended calls that may fill keys. */
    private val pinnedSignatures: MutableMap<Uuid, MutableSet<String>> = ConcurrentHashMap()

    /** A job's pinned reads: the tool, with any arguments, for this run. */
    private val nameGrants: MutableMap<Uuid, MutableSet<String>> = ConcurrentHashMap()

    /**
     * Runs that read (or may read) personal data through a pin: outside text, so nothing may
     * leave except the exact pins and the app's own delivery (see ToolApprovalDefaults.allowedInSealedRun).
     */
    private val sealedIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /**
     * Read-only web tools a sub-agent may inherit from the live chat that dispatched it, when
     * that chat would run them without asking (YOLO, or "Allow in this chat"). Without them a
     * delegated research task saw only search snippets. Reads only: headless runs never write
     * (LocalTools passes allowWrite = false: no POST, PUT, PATCH or DELETE).
     */
    val SUBAGENT_INHERITABLE: Set<String> = setOf("web_fetch", "web_extract", "scrape_web")

    /**
     * Runs that may only SEE the tools they are allowed to run unattended (a scheduled job that
     * does not park for approval). Offering the rest just made the model call them, get refused
     * and pay for the round ("N blocked"). In-memory: the run dies with the process anyway.
     */
    private val unattendedOnlyIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** Per-run thinking caps (see [capReasoning]). */
    private val reasoningCaps: MutableMap<Uuid, me.rerere.ai.core.ReasoningLevel> = ConcurrentHashMap()

    /**
     * Turns the app started itself in a conversation he otherwise uses (the room standup, any turn
     * whose message the app wrote), counted so overlapping ones nest. While one runs he is not
     * present for that conversation: no My servers, no web_fetch writes, no keys
     * (McpUrlGuard.isInteractiveCaller). Approvals and browser routing are untouched. In-memory.
     */
    private val appTurns: MutableMap<Uuid, Int> = ConcurrentHashMap()

    fun beginAppTurn(conversationId: Uuid) {
        appTurns.merge(conversationId, 1, Int::plus)
    }

    fun endAppTurn(conversationId: Uuid) {
        appTurns.computeIfPresent(conversationId) { _, n -> (n - 1).takeIf { it > 0 } }
    }

    /** True while a turn the app started runs in this conversation ([beginAppTurn]). */
    fun inAppTurn(conversationId: Uuid): Boolean = (appTurns[conversationId] ?: 0) > 0

    /** The ids present at [init] (previous-process leftovers); the startup
     *  sweep targets exactly these, so a run marked since boot can never be swept. */
    private val restoredIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    @Volatile private var prefs: SharedPreferences? = null

    /**
     * Must be called once during app startup (before any worker fires) to restore
     * any IDs that were persisted before a process kill. Safe to call multiple times.
     */
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        p.getString(PREFS_KEY, null)?.split(',')?.forEach { raw ->
            if (raw.isNotBlank()) {
                runCatching { ids.add(Uuid.parse(raw.trim())) }
                    .onFailure { Log.w(TAG, "init: could not parse stored UUID '$raw'") }
            }
        }
        p.getString(PREFS_KEY_AUTO_APPROVE, null)?.split(',')?.forEach { raw ->
            if (raw.isNotBlank()) {
                runCatching { autoApproveIds.add(Uuid.parse(raw.trim())) }
                    .onFailure { Log.w(TAG, "init: could not parse stored auto-approve UUID '$raw'") }
            }
        }
        p.getString(PREFS_KEY_OWNER_CHANNEL, null)?.split(',')?.forEach { raw ->
            if (raw.isNotBlank()) {
                runCatching { ownerChannelIds.add(Uuid.parse(raw.trim())) }
                    .onFailure { Log.w(TAG, "init: could not parse stored owner-channel UUID '$raw'") }
            }
        }
        Log.d(TAG, "init: restored ${ids.size} headless IDs + ${autoApproveIds.size} auto-approve IDs from prefs")
        restoredIds.addAll(sweepCandidates(ids, autoApproveIds, ownerChannelIds))
    }

    /**
     * Mark FULLY headless: no in-app UI AND no other approval channel. Tools
     * auto-approve. Use for cron / sub-agent / workflow / skill-tester /
     * external-automation flows.
     */
    fun mark(conversationId: Uuid) {
        ids.add(conversationId)
        autoApproveIds.add(conversationId)
        persistIds()
    }

    /**
     * Mark one of the owner's own channels (the Telegram bot's chat): the conversation has no
     * in-app UI (so browser tools run pool-headless and the fast-path router is skipped), but
     * it has its OWN approval channel, so tools still go through the per-tool approval gate. It
     * is the owner's conversation, not a throwaway run: the startup sweep never touches it
     * (it used to rename it "[Interrupted]" and delete it a week later).
     */
    fun markOwnerChannel(conversationId: Uuid) {
        ids.add(conversationId)
        // Deliberately NOT added to autoApproveIds.
        ownerChannelIds.add(conversationId)
        persistIds()
    }

    fun isOwnerChannel(conversationId: Uuid): Boolean = conversationId in ownerChannelIds

    fun unmark(conversationId: Uuid) {
        ids.remove(conversationId)
        autoApproveIds.remove(conversationId)
        toolGrants.remove(conversationId)
        grantedNames.remove(conversationId)
        inheritedNames.remove(conversationId)
        pinnedSignatures.remove(conversationId)
        nameGrants.remove(conversationId)
        sealedIds.remove(conversationId)
        unattendedOnlyIds.remove(conversationId)
        reasoningCaps.remove(conversationId)
        ownerChannelIds.remove(conversationId)
        persistIds()
    }

    /** Show this run only the tools it may run unattended (plus any one-run grant). */
    fun markUnattendedOnly(conversationId: Uuid) {
        unattendedOnlyIds.add(conversationId)
    }

    fun isUnattendedOnly(conversationId: Uuid): Boolean = conversationId in unattendedOnlyIds

    /**
     * Cap this run's thinking at [level] (the Daily brief). The turn applies it to its own copy
     * of the assistant, so the assistant's setting for every other chat stays as it is.
     * In-memory and cleared by [unmark]: the cap covers exactly this run.
     */
    fun capReasoning(conversationId: Uuid, level: me.rerere.ai.core.ReasoningLevel) {
        reasoningCaps[conversationId] = level
    }

    /** The thinking cap for this run, or null (see [capReasoning]). */
    fun reasoningCap(conversationId: Uuid): me.rerere.ai.core.ReasoningLevel? = reasoningCaps[conversationId]

    /** Names of tools granted for this conversation's resumed run (see [grantTool]). */
    fun grantedToolNames(conversationId: Uuid): Set<String> = grantedNames[conversationId]?.toSet().orEmpty()

    /**
     * Approve a blocked tool for this conversation's next headless run.
     *
     * The grant is bound to the approved ARGUMENTS, not just the tool
     * name. The resume is a fresh model turn, so it may call the same tool with a different
     * command / path / recipient than the one the user read in the notification; a name-only
     * grant would execute that unseen call headlessly. The signature is the same canonical
     * form the loop guard uses (sorted keys), so key order and whitespace do not matter.
     */
    fun grantTool(conversationId: Uuid, toolName: String, argsJson: String, pinned: Boolean = false) {
        val signature = me.rerere.rikkahub.data.ai.canonicalToolSignature(toolName, argsJson)
        toolGrants.getOrPut(conversationId) { ConcurrentHashMap.newKeySet() }.add(signature)
        grantedNames.getOrPut(conversationId) { ConcurrentHashMap.newKeySet() }.add(toolName)
        // [pinned]: a job's pinned exact call, which he approved once and pinned (a parked
        // run's one-time approval is not one).
        if (pinned) pinnedSignatures.getOrPut(conversationId) { ConcurrentHashMap.newKeySet() }.add(signature)
    }

    /** The job's exact pinned calls in this run, as canonical signatures (see [grantTool]). */
    fun pinnedCalls(conversationId: Uuid): Set<String> = pinnedSignatures[conversationId]?.toSet().orEmpty()

    /** A pinned read: [toolName] may run in this run with any arguments. */
    fun grantToolName(conversationId: Uuid, toolName: String) {
        nameGrants.getOrPut(conversationId) { ConcurrentHashMap.newKeySet() }.add(toolName)
        grantedNames.getOrPut(conversationId) { ConcurrentHashMap.newKeySet() }.add(toolName)
    }

    /** True when [toolName] was pinned as a read for this run (see [grantToolName]). */
    fun toolNameGranted(conversationId: Uuid, toolName: String): Boolean =
        nameGrants[conversationId]?.contains(toolName) == true

    /** Seal this run: it reads personal data, so only its pins may leave (cleared by [unmark]). */
    fun markSealed(conversationId: Uuid) {
        sealedIds.add(conversationId)
    }

    fun isSealed(conversationId: Uuid): Boolean = conversationId in sealedIds

    /** Let this headless run use [names] (a subset of [SUBAGENT_INHERITABLE]) unattended. */
    fun inheritTools(conversationId: Uuid, names: Set<String>) {
        val kept = names intersect SUBAGENT_INHERITABLE
        if (kept.isEmpty()) inheritedNames.remove(conversationId) else inheritedNames[conversationId] = kept
    }

    /** The tools this run inherited from the chat that dispatched it (see [inheritTools]). */
    fun inheritedToolNames(conversationId: Uuid): Set<String> = inheritedNames[conversationId].orEmpty()

    /** True when exactly this (tool, arguments) pair was approved for the conversation. */
    fun toolGranted(conversationId: Uuid, toolName: String, argsJson: String): Boolean =
        toolGrants[conversationId]?.contains(
            me.rerere.rikkahub.data.ai.canonicalToolSignature(toolName, argsJson),
        ) == true

    /**
     * True if this conversation is browser-headless (caller has no in-app chat UI).
     * Used by browser-tool routing, the fast-path router skip, and the sub-agent
     * recursion guard. Returns true for BOTH `mark()` and `markOwnerChannel()` callers.
     */
    fun isHeadless(conversationId: Uuid): Boolean = conversationId in ids

    /**
     * True if side-effecting tools should auto-approve in this conversation.
     * Returns true ONLY for `mark()` callers (no approval channel at all).
     * Telegram bot conversations marked via `markOwnerChannel()` return false
     * here so the inline-keyboard approval flow in TelegramBotService can fire.
     */
    fun shouldAutoApprove(conversationId: Uuid): Boolean = conversationId in autoApproveIds

    /**
     * Returns a snapshot of all currently-active IDs (both headless variants).
     * Used by the startup sweep to detect orphans from killed workers.
     */
    fun activeIds(): Set<Uuid> = ids.toSet()

    /** The ids [init] restored (previous-process leftovers only). */
    fun restoredIds(): Set<Uuid> = restoredIds.toSet()

    // clearAll() deleted: its KDoc claimed "called after the startup
    // sweep" but no caller existed anywhere (the startup sweep uses restoredIds() then
    // per-id unmark). A surviving-and-lying seam is worse than none.

    private fun persistIds() {
        val p = prefs ?: return
        p.edit()
            .putString(PREFS_KEY, ids.joinToString(",") { it.toString() })
            .putString(PREFS_KEY_AUTO_APPROVE, autoApproveIds.joinToString(",") { it.toString() })
            .putString(PREFS_KEY_OWNER_CHANNEL, ownerChannelIds.joinToString(",") { it.toString() })
            .apply()
    }
}

/**
 * The marks a previous process left that the startup sweep may clean up: every headless run,
 * minus the owner's own channels, which are conversations to keep, not runs that died.
 */
internal fun sweepCandidates(headless: Set<Uuid>, autoApprove: Set<Uuid>, ownerChannels: Set<Uuid>): Set<Uuid> =
    (headless + autoApprove) - ownerChannels

/**
 * [level] held to at most [cap]. Off stays off and auto stays auto (the provider's own choice,
 * as in `stepReasoningLevel`); a null cap changes nothing.
 */
internal fun cappedReasoningLevel(
    level: me.rerere.ai.core.ReasoningLevel,
    cap: me.rerere.ai.core.ReasoningLevel?,
): me.rerere.ai.core.ReasoningLevel = when {
    cap == null || !level.isEnabled || level == me.rerere.ai.core.ReasoningLevel.AUTO -> level
    level.ordinal > cap.ordinal -> cap
    else -> level
}

package me.rerere.rikkahub.data.ai

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

/**
 * PER-TURN record of "did the agent take the user out of Axon Agent?"
 *
 * This used to be process-global mutable state ([reset] at every turn start), so a headless
 * turn (cron / Telegram / sub-agent) finishing could wipe or corrupt the interactive turn's
 * record — the post-turn auto-return logic could then yank the user out of an app they had
 * opened themselves, or a headless turn could fire the auto-return at all. State is now keyed
 * by conversation id: each turn begins/ends its own slot, and headless turns never reach the
 * auto-return path (see GenerationLoop.handleAutoReturnAfterTurn).
 *
 * Tools that cannot resolve a conversation id record into [unattributed], which the
 * interactive auto-return still considers (best-effort back-compat) but which never creates a
 * navigation decision for a headless conversation.
 */
object AgentTurnTracker {

    private class TurnState {
        @Volatile var navigatedAway: Boolean = false
        @Volatile var destination: String? = null
        @Volatile var didAutomate: Boolean = false
    }

    private val turns = ConcurrentHashMap<Uuid, TurnState>()

    /** Tools invoked without a resolvable conversation id (legacy call sites). */
    private val unattributed = TurnState()

    /**
     * Per-package timestamp recording the last time the agent itself interacted with a
     * package. Deliberately process-wide (not per-turn): the suppression window outlives the
     * turn so the last few flaps after it ends are still filtered.
     */
    private val touchedPackages = ConcurrentHashMap<String, Long>()

    /**
     * Start a fresh per-turn slot. A headless turn only touches its own id; callers that
     * could not resolve an id (legacy paths) reuse the unattributed slot.
     */
    fun beginTurn(conversationId: Uuid?) {
        if (conversationId == null) {
            resetUnattributed()
        } else {
            turns[conversationId] = TurnState()
        }
    }

    /** Drop this turn's slot so a later unrelated turn can never read stale navigation. */
    fun endTurn(conversationId: Uuid?) {
        if (conversationId == null) {
            resetUnattributed()
        } else {
            turns.remove(conversationId)
        }
    }

    fun recordNavigatedAway(conversationId: Uuid?, packageName: String?) {
        val state = stateForRecord(conversationId)
        state.navigatedAway = true
        if (!packageName.isNullOrBlank()) state.destination = packageName
    }

    /**
     * Called by automation tools (tap, click_node, set_text, swipe, scroll, global_action)
     * when they perform an action against another app. Distinguishes "the agent opened X
     * and used it" (auto-return makes sense) from "the agent opened X for the user to use"
     * (auto-return would yank the user out of where they want to be).
     */
    fun recordAutomationAction(conversationId: Uuid? = null) {
        stateForRecord(conversationId).didAutomate = true
    }

    fun didNavigateAway(conversationId: Uuid? = null): Boolean =
        ownState(conversationId)?.navigatedAway == true || unattributed.navigatedAway

    fun didAutomate(conversationId: Uuid? = null): Boolean =
        ownState(conversationId)?.didAutomate == true || unattributed.didAutomate

    fun lastDestination(conversationId: Uuid? = null): String? =
        ownState(conversationId)?.destination ?: unattributed.destination

    /** Marks [packageName] (and any pkg in [extras]) as freshly touched by the agent. */
    fun touchPackage(packageName: String, vararg extras: String) {
        val now = System.currentTimeMillis()
        touchedPackages[packageName] = now
        extras.forEach { touchedPackages[it] = now }
    }

    /**
     * True if the agent itself touched [packageName] within [withinMs]. Used by the
     * notification listener to drop forward-to-Telegram for packages the user did not
     * interact with — the agent did, and the resulting status notifications are not new
     * information for the user.
     */
    fun isFreshlyTouched(packageName: String, withinMs: Long = 60_000L): Boolean {
        val ts = touchedPackages[packageName] ?: return false
        return System.currentTimeMillis() - ts < withinMs
    }

    /** Test seam: how many turns currently hold a slot (leak detection). */
    internal fun activeTurnCount(): Int = turns.size

    /** Test seam: clear all per-turn state (the package suppression window stays). */
    internal fun clearForTest() {
        turns.clear()
        resetUnattributed()
    }

    private fun resetUnattributed() {
        unattributed.navigatedAway = false
        unattributed.destination = null
        unattributed.didAutomate = false
    }

    private fun stateForRecord(conversationId: Uuid?): TurnState =
        if (conversationId == null) unattributed else turns.getOrPut(conversationId) { TurnState() }

    private fun ownState(conversationId: Uuid?): TurnState? =
        conversationId?.let { turns[it] }
}

/** Conversation id for turn-scoped tracking, or null for legacy/headless tool factories. */
internal fun ToolInvocationContext.conversationUuid(): Uuid? =
    callerConversationId?.let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }

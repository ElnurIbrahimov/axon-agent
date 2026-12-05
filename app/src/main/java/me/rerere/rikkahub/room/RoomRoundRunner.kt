package me.rerere.rikkahub.room

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.isActive

/**
 * audit/rooms P3 - runs one round: speak, decide whether that was a pass, repeat.
 *
 * The runner owns no Android types and no ChatService reference. Everything it touches arrives
 * through [Hooks], which is what makes "a whole round" testable with a fake speaker instead of a
 * device (the P3 exit criterion).
 *
 * Responsibilities kept here rather than in ChatService:
 *
 *  - the cap is re-checked even though [RoomScheduler] already applied it (a bug in a mode's
 *    planner must not become a cost bug);
 *  - no member is woken twice;
 *  - a user Stop between wakes ends the round cleanly with `stopped = true` instead of throwing
 *    out of the middle of the loop (the caller still sees a consistent outcome to log/summarise);
 *  - the pass decision is made from the transcript diff, never from the model's own claim.
 */
class RoomRoundRunner {

    /**
     * @param speak run one member's turn. Returns false when the turn FAILED (the model call
     *   errored, so no message was produced); expected to return when the turn completed.
     * @param transcript the conversation's current messages, tail-most last.
     * @param onPass persist the pass marker for a wake that said nothing.
     * @param isStopped user-level stop that does not necessarily cancel the calling coroutine.
     * @param nextWake optional extension hook used by `host_invites`; returning a wake lets the
     *   host escalate to a colleague it named in its own reply.
     */
    data class Hooks(
        val speak: suspend (RoomWake) -> Boolean,
        val transcript: () -> List<UIMessage>,
        val onPass: suspend (RoomWake) -> Unit,
        /** Take back what a turn wrote (a lone host's PASS, before it answers again). */
        val discard: suspend (RoomWake) -> Unit = {},
        /** Persist the failure so the transcript does not claim silence. */
        val onFail: suspend (RoomWake) -> Unit = {},
        val isStopped: () -> Boolean = { false },
        val nextWake: (suspend (spoken: List<Uuid>, last: RoomWake, transcript: List<UIMessage>) -> RoomWake?)? = null,
    )

    data class Outcome(
        val wakes: List<RoomWake>,
        val spoke: List<Uuid>,
        val passed: List<Uuid>,
        /** Wakes whose model call failed. Neither speech nor silence: the turn did not happen. */
        val failed: List<Uuid> = emptyList(),
        val stopped: Boolean,
        /**
         * True when the round ended because a wake left a tool waiting for the user. The next
         * member must not speak over an unresolved approval: the user would see two agents
         * typing behind one dialog, and the second turn would read a transcript whose first
         * half is still pending.
         */
        val pendingApproval: Boolean = false,
        /**
         * The round hit [RoomScheduler.MAX_ROUND_TOKENS] and stopped
         * early. Distinct from [stopped] (the user asked it to stop): nobody asked, the round ran
         * out of the budget it is allowed to spend on one user message.
         */
        val budgetExhausted: Boolean = false,
    )

    suspend fun run(first: List<RoomWake>, hooks: Hooks): Outcome {
        val queue = ArrayDeque(first)
        val wakes = mutableListOf<RoomWake>()
        val spoke = mutableListOf<Uuid>()
        val passed = mutableListOf<Uuid>()
        val failed = mutableListOf<Uuid>()
        var stopped = false
        var pendingApproval = false
        // The second cost axis. See MAX_ROUND_TOKENS.
        var tokens = 0
        var budgetExhausted = false

        while (queue.isNotEmpty()) {
            if (hooks.isStopped() || !coroutineContext.isActive) {
                stopped = true
                break
            }
            val wake = queue.removeFirst()
            // Defence in depth: the scheduler already applied both rules.
            if (wake.member in spoke || wake.member in passed || wake.member in failed) continue
            if (wakes.size >= RoomScheduler.MAX_WAKES_PER_ROUND) break

            val before = hooks.transcript()
            val ok = hooks.speak(wake)
            wakes += wake

            // A failed call is not a pass. The old code diffed the
            // transcript, and a failed turn produces no message at all, which is exactly the
            // shape of a silent wake: the round strip said "1 passed" for an error.
            if (!ok) {
                failed += wake.member
                hooks.onFail(wake)
                if (hooks.transcript().anyPendingTool()) {
                    pendingApproval = true
                    break
                }
                continue
            }

            val produced = hooks.transcript().drop(before.size)
            // Summed from the messages the wake actually produced: a member that passed still
            // paid for the call that decided to pass.
            tokens += produced.sumOf { message -> message.usage?.totalTokens ?: 0 }
            if (tokens >= RoomScheduler.MAX_ROUND_TOKENS) {
                budgetExhausted = true
                break
            }
            // PASS (with a note too) is silence where this wake's cue offered it: its reason does,
            // or it is a host with others due after it ([passOffered]). Elsewhere only an
            // uppercase "PASS" or "PASS." is; "Pass." to a real question is an answer.
            if (RoomPass.isPass(produced, passOffered = wake.passOffered)) {
                // A host answering alone that said PASS would leave him with no answer at all: its
                // PASS goes, and it answers once more, told nobody else will.
                val again = RoomPass.answerAlone(wake)?.takeIf { queue.isEmpty() }
                if (again != null) {
                    hooks.discard(wake)
                    queue.addFirst(again)
                    continue
                }
                hooks.onPass(wake)
                passed += wake.member
            } else {
                spoke += wake.member
            }

            val spokenNow = spoke + passed + failed
            // A wake that parked a tool for approval ends the round: the next member must not
            // read (or talk over) a half-finished turn.
            if (hooks.transcript().anyPendingTool()) {
                pendingApproval = true
                break
            }
            val next = hooks.nextWake?.invoke(spokenNow, wake, hooks.transcript())
            if (next != null && wakes.size < RoomScheduler.MAX_WAKES_PER_ROUND) {
                queue.addLast(next)
            }
        }

        return Outcome(
            wakes = wakes,
            spoke = spoke,
            passed = passed,
            failed = failed,
            stopped = stopped,
            pendingApproval = pendingApproval,
            budgetExhausted = budgetExhausted,
        )
    }
}

/** True when any turn in the transcript is still waiting for the user's approval decision. */
internal fun List<UIMessage>.anyPendingTool(): Boolean =
    any { message -> message.parts.any { part -> part is UIMessagePart.Tool && part.isPending } }

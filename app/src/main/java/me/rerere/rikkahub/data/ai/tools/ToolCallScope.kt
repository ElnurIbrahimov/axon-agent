package me.rerere.rikkahub.data.ai.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The call a tool is running for, in its coroutine: lets a tool tie live state to its own card.
 * [envelopeEndsAtElapsedMs] is when the loop cancels the call, on the monotonic
 * [android.os.SystemClock.elapsedRealtime] clock its timeout counts by, when it knows: a tool that
 * waits on others can stop in time to answer with what it has. [hostGrant] is the host when his
 * "Allow <host> for this task" covered this call (HOST_GRANT_KEY on its part): termux_run_command
 * then runs it clean (hostGrantInvocation). [approvedTarget] is the button the owner approved
 * pressing on this call's card, and [pressCautious] whether presses are judged with the wider list
 * ([SensitiveTargets.cautiousFor]): a screen tool checks what it is about to press against both,
 * right before it presses.
 */
class ToolCallScope(
    val toolCallId: String,
    val envelopeEndsAtElapsedMs: Long? = null,
    val hostGrant: String? = null,
    val approvedTarget: SensitiveTargets.Target? = null,
    val pressCautious: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolCallScope>
}

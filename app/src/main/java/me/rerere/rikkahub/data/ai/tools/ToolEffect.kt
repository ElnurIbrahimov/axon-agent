package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What a mutating tool actually knows about its own effect.
 *
 * Eight tools reported `success: true` when all they knew was that the binder call did not throw:
 * `send_sms` asserted delivery after `sendTextMessage(..., null, null)`, `notification_reply`
 * promised WhatsApp/Telegram delivery after a void `pi.send()`, and volume/ringer/DND reported
 * success with the getter sitting unused a few lines away. "Didn't throw" is not "happened".
 *
 * The contract: a tool reports [VERIFIED] only when it read the new state back and it matches;
 * [FAILED] when it read the new state back and it contradicts the request, or when the command
 * reported its own failure (non-zero exit, error envelope); [DISPATCHED] when the command was
 * accepted but the effect could not be observed; [UNKNOWN] when the platform gives no way to tell.
 *
 * `effect` answers "how well do we know it happened"; `success` answers "did the tool do what it
 * was asked". They are separate fields because they answer separate questions: a dispatched effect
 * (the SMS left the phone) is still success for the caller, while a failed readback is not.
 */
internal enum class ToolEffect(val wire: String) {
    VERIFIED("verified"),
    DISPATCHED("dispatched"),
    UNKNOWN("unknown"),
    FAILED("failed"),
}

/**
 * The verdict for a setter that can be read back: [VERIFIED] when the observed value matches the
 * requested one, [FAILED] when the platform kept a different value, and [DISPATCHED] when the state
 * could not be read at all (no observation, so no verdict). Pure so the mapping is unit-testable.
 */
internal fun readbackEffect(observed: Any?, requested: Any?): ToolEffect = when {
    observed == null -> ToolEffect.DISPATCHED
    observed == requested -> ToolEffect.VERIFIED
    else -> ToolEffect.FAILED
}

/**
 * The verdict for a process that reports its own exit status (ssh, shizuku, termux, workspace).
 *
 * A real status is an observation: zero verifies, non-zero is an observed failure. A missing status
 * (channel torn down before the process reported) is [ToolEffect.UNKNOWN]. A run that hit the
 * timeout without completing is a failure even when the transport still reports a status.
 */
internal fun exitCodeEffect(exitCode: Int?, timedOut: Boolean = false): ToolEffect = when {
    timedOut -> ToolEffect.FAILED
    exitCode == null -> ToolEffect.UNKNOWN
    exitCode == 0 -> ToolEffect.VERIFIED
    else -> ToolEffect.FAILED
}

/**
 * Adds the honest `effect` field (and a matching `success`) to a tool's JSON envelope.
 *
 * [ok] defaults to "the effect was not an observed failure": dispatched and unknown envelopes are
 * successes, because the tool did what it was asked and simply could not prove it. A tool that
 * knows better (an exit code, a measured artefact) passes its own verdict.
 */
internal fun JsonObject.withEffect(
    effect: ToolEffect,
    ok: Boolean = effect != ToolEffect.FAILED,
): JsonObject = JsonObject(
    toMutableMap().apply {
        put("effect", kotlinx.serialization.json.JsonPrimitive(effect.wire))
        put("success", kotlinx.serialization.json.JsonPrimitive(ok))
    },
)

/** Envelope for a command that was accepted but whose effect cannot be observed. */
internal fun dispatchedEnvelope(vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
    fields.forEach { (key, value) -> put(key, value) }
}.withEffect(ToolEffect.DISPATCHED, ok = true)

/**
 * Like [withEffect], but leaves `success` alone.
 *
 * Some tools already publish a non-boolean `success` (the batch tools report a COUNT). Overwriting it
 * with a verdict would silently break their documented wire contract, so those tools get the verdict
 * as a separate `effect` field only.
 */
internal fun JsonObject.withEffectField(effect: ToolEffect): JsonObject = JsonObject(
    toMutableMap().apply {
        put("effect", kotlinx.serialization.json.JsonPrimitive(effect.wire))
    },
)

package me.rerere.rikkahub.data.intentions

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity

/**
 * The cue lifecycle, in code and pure (memory plan 2):
 * - draft --Arm--> armed (an implicit cue waits in draft until he taps Arm);
 * - armed --Matched--> fired, at most once per arming (fire count +1);
 * - fired --NotNow--> armed again for one more fire, quiet for 24 h (a match then is ignored);
 * - fired --Never--> cancelled;
 * - Done or the commitment closing --> done; Expire, or a match after expires_at --> expired;
 * - three fires at most: the answer after the third retires the cue as done.
 * Done, cancelled and expired are final. An event that does not apply returns the row unchanged.
 */
object IntentionLifecycle {
    const val MAX_FIRES = 3
    const val NOT_NOW_COOLDOWN_MS = 24L * 60 * 60 * 1000

    fun next(row: IntentionCueEntity, event: CueEvent, nowMs: Long): IntentionCueEntity {
        if (row.state in CueStates.TERMINAL) return row
        return when (event) {
            CueEvent.Arm -> when {
                row.state != CueStates.DRAFT && row.state != CueStates.FIRED -> row
                expired(row, nowMs) -> row.moveTo(CueStates.EXPIRED, nowMs)
                row.fireCount >= MAX_FIRES -> row.moveTo(CueStates.DONE, nowMs)
                // Arming by hand also ends a "not now" pause: he asked for it again.
                else -> row.copy(
                    state = CueStates.ARMED,
                    armedAt = nowMs,
                    metaJson = IntentionMeta.with(row.metaJson, IntentionMeta.COOLDOWN_UNTIL, null),
                    updatedAt = nowMs,
                )
            }
            is CueEvent.Matched -> when {
                row.state != CueStates.ARMED -> row
                expired(row, event.atMs) -> row.moveTo(CueStates.EXPIRED, nowMs)
                (row.cooldownUntil ?: 0L) > event.atMs -> row
                row.fireCount >= MAX_FIRES -> row.moveTo(CueStates.DONE, nowMs)
                else -> row.copy(
                    state = CueStates.FIRED,
                    fireCount = row.fireCount + 1,
                    firedAt = event.atMs,
                    metaJson = IntentionMeta.with(row.metaJson, IntentionMeta.COOLDOWN_UNTIL, null),
                    updatedAt = nowMs,
                )
            }
            is CueEvent.NotNow -> when {
                row.state != CueStates.FIRED -> row
                row.fireCount >= MAX_FIRES -> row.moveTo(CueStates.DONE, nowMs)
                else -> {
                    val cooled = IntentionMeta.with(
                        row.metaJson,
                        IntentionMeta.COOLDOWN_UNTIL,
                        JsonPrimitive(event.atMs + NOT_NOW_COOLDOWN_MS),
                    )
                    row.copy(
                        state = CueStates.ARMED,
                        metaJson = IntentionMeta.with(cooled, IntentionMeta.NOT_NOW, JsonPrimitive(row.notNowCount + 1)),
                        updatedAt = nowMs,
                    )
                }
            }
            CueEvent.Never -> row.moveTo(CueStates.CANCELLED, nowMs)
            CueEvent.Done, CueEvent.CommitmentClosed -> row.moveTo(CueStates.DONE, nowMs)
            CueEvent.Expire -> row.moveTo(CueStates.EXPIRED, nowMs)
        }
    }

    private fun expired(row: IntentionCueEntity, atMs: Long): Boolean = row.expiresAt != null && atMs >= row.expiresAt

    private fun IntentionCueEntity.moveTo(state: String, nowMs: Long) = copy(state = state, updatedAt = nowMs)
}

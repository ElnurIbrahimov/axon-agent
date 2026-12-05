package me.rerere.rikkahub.data.intentions

import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Memory plan 3.1 - the cue lifecycle reducer, every transition. */
class IntentionLifecycleTest {

    private val t0 = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    private fun row(state: String, fireCount: Int = 0, expiresAt: Long? = null) = IntentionCueEntity(
        commitmentId = "c1",
        cueType = CueTypes.PERSON,
        cueJson = CueSpecs.encode(CueSpec(type = CueTypes.PERSON, person = "İlqar")),
        state = state,
        origin = CueOrigins.EXPLICIT,
        fireCount = fireCount,
        expiresAt = expiresAt,
        createdAt = t0,
        updatedAt = t0,
    )

    private fun next(row: IntentionCueEntity, event: CueEvent, now: Long = t0 + hour) =
        IntentionLifecycle.next(row, event, now)

    @Test
    fun `a draft arms`() {
        val armed = next(row(CueStates.DRAFT), CueEvent.Arm)
        assertEquals(CueStates.ARMED, armed.state)
        assertEquals(t0 + hour, armed.armedAt)
        assertEquals(t0 + hour, armed.updatedAt)
    }

    @Test
    fun `a match fires an armed cue once`() {
        val fired = next(row(CueStates.ARMED), CueEvent.Matched(t0 + hour))
        assertEquals(CueStates.FIRED, fired.state)
        assertEquals(1, fired.fireCount)
        assertEquals(t0 + hour, fired.firedAt)
        // A second match while fired changes nothing.
        assertSame(fired, next(fired, CueEvent.Matched(t0 + 2 * hour)))
        // A draft does not fire.
        val draft = row(CueStates.DRAFT)
        assertSame(draft, next(draft, CueEvent.Matched(t0 + hour)))
    }

    @Test
    fun `not now re-arms with a 24 hour pause that ignores matches`() {
        val fired = next(row(CueStates.ARMED), CueEvent.Matched(t0))
        val paused = next(fired, CueEvent.NotNow(t0 + hour))
        assertEquals(CueStates.ARMED, paused.state)
        assertEquals(t0 + hour + IntentionLifecycle.NOT_NOW_COOLDOWN_MS, paused.cooldownUntil)
        assertEquals(1, paused.notNowCount)
        // Inside the pause: ignored.
        assertSame(paused, next(paused, CueEvent.Matched(t0 + 5 * hour)))
        // After it: fires again, and the pause is cleared.
        val again = next(paused, CueEvent.Matched(t0 + hour + IntentionLifecycle.NOT_NOW_COOLDOWN_MS + 1))
        assertEquals(CueStates.FIRED, again.state)
        assertEquals(2, again.fireCount)
        assertNull(again.cooldownUntil)
    }

    @Test
    fun `three fires at most`() {
        var cue = row(CueStates.ARMED)
        var at = t0
        repeat(IntentionLifecycle.MAX_FIRES) { i ->
            cue = next(cue, CueEvent.Matched(at), now = at)
            assertEquals(CueStates.FIRED, cue.state)
            assertEquals(i + 1, cue.fireCount)
            at += hour
            cue = next(cue, CueEvent.NotNow(at), now = at)
            at += IntentionLifecycle.NOT_NOW_COOLDOWN_MS + hour
        }
        // The answer after the third fire retires it.
        assertEquals(CueStates.DONE, cue.state)
        assertEquals(3, cue.fireCount)
    }

    @Test
    fun `never cancels and done or a closed commitment finish`() {
        val fired = next(row(CueStates.ARMED), CueEvent.Matched(t0))
        assertEquals(CueStates.CANCELLED, next(fired, CueEvent.Never).state)
        assertEquals(CueStates.DONE, next(fired, CueEvent.Done).state)
        assertEquals(CueStates.DONE, next(row(CueStates.ARMED), CueEvent.CommitmentClosed).state)
        assertEquals(CueStates.DONE, next(row(CueStates.DRAFT), CueEvent.CommitmentClosed).state)
    }

    @Test
    fun `expiry expires and final states stay final`() {
        assertEquals(CueStates.EXPIRED, next(row(CueStates.ARMED), CueEvent.Expire).state)
        // A match after expires_at expires instead of firing.
        val late = row(CueStates.ARMED, expiresAt = t0 + hour)
        assertEquals(CueStates.EXPIRED, next(late, CueEvent.Matched(t0 + 2 * hour)).state)
        for (state in CueStates.TERMINAL) {
            val final = row(state)
            for (event in listOf(CueEvent.Arm, CueEvent.Matched(t0), CueEvent.NotNow(t0), CueEvent.Never, CueEvent.Done)) {
                assertSame("$state + $event", final, next(final, event))
            }
        }
    }

    @Test
    fun `arming a fired cue by hand ends the pause, but not past three fires`() {
        val fired = next(row(CueStates.ARMED), CueEvent.Matched(t0))
        val rearmed = next(fired, CueEvent.Arm)
        assertEquals(CueStates.ARMED, rearmed.state)
        assertNull(rearmed.cooldownUntil)
        val spent = row(CueStates.FIRED, fireCount = IntentionLifecycle.MAX_FIRES)
        assertEquals(CueStates.DONE, next(spent, CueEvent.Arm).state)
    }
}

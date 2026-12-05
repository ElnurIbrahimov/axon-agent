package me.rerere.rikkahub.data.intentions

import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.exp
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Memory plan 3.1 - remind only when he is likely to have forgotten. */
class LikelyForgottenTest {

    private val baku: ZoneId = ZoneId.of("Asia/Baku")
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    private fun at(hourOfDay: Int, minute: Int = 0, dayOfMonth: Int = 10): Long =
        LocalDateTime.of(2026, 11, dayOfMonth, hourOfDay, minute).atZone(baku).toInstant().toEpochMilli()

    private fun cue(
        armedAt: Long,
        origin: String = CueOrigins.IMPLICIT,
        exposures: Int = 0,
        lastExposureAt: Long? = null,
        fireCount: Int = 0,
    ) = IntentionCueEntity(
        commitmentId = "c1",
        cueType = CueTypes.PERSON,
        cueJson = "{}",
        state = CueStates.ARMED,
        origin = origin,
        armedAt = armedAt,
        fireCount = fireCount,
        exposures = exposures,
        lastExposureAt = lastExposureAt,
        createdAt = armedAt,
        updatedAt = armedAt,
    )

    @Test
    fun `strength doubles per encounter and stops at 30 days`() {
        assertEquals(day / 2, LikelyForgotten.strengthMs(0))
        assertEquals(day, LikelyForgotten.strengthMs(1))
        assertEquals(4 * day, LikelyForgotten.strengthMs(3))
        assertEquals(30 * day, LikelyForgotten.strengthMs(6))
        assertEquals(30 * day, LikelyForgotten.strengthMs(40))
        assertEquals(exp(-1.0), LikelyForgotten.pRemember(0L, day, exposures = 1), 1e-9)
        assertEquals(1.0, LikelyForgotten.pRemember(0L, 0L, exposures = 1), 1e-9)
    }

    @Test
    fun `reminds once p drops below one half`() {
        val armed = at(9)
        // One encounter: S = 1 day, p < 0.5 after ln 2 days (about 16.6 h).
        val seen = cue(armedAt = armed - 2 * day, exposures = 1, lastExposureAt = armed - 2 * day, fireCount = 1)
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(seen, at(12), baku))
        // A cue that fired once already goes through the test (its first fire skips it).
        val fresh = cue(armedAt = at(9), exposures = 1, lastExposureAt = at(9) - 13 * hour, fireCount = 1)
        // Armed at 09:00 counts as having it in mind: at 12:00 p = exp(-3/24) > 0.5.
        val quiet = LikelyForgotten.decide(fresh, at(12), baku)
        assertTrue(quiet is LikelyForgotten.Decision.Silent)
        // It may remind from the moment p reaches one half: armed + S x ln 2.
        val expected = at(9) + kotlin.math.ceil(day * kotlin.math.ln(2.0)).toLong()
        assertEquals(expected, (quiet as LikelyForgotten.Decision.Silent).untilMs)
    }

    @Test
    fun `silent within 12 hours of a mention`() {
        val row = cue(armedAt = at(9) - 10 * day, exposures = 1, lastExposureAt = at(12) - 11 * hour, fireCount = 1)
        val decision = LikelyForgotten.decide(row, at(12), baku)
        assertTrue(decision is LikelyForgotten.Decision.Silent)
        assertTrue((decision as LikelyForgotten.Decision.Silent).untilMs >= at(12) - 11 * hour + 12 * hour)
        // Two days after the mention (p = exp(-2) at S = 1 day), the reminder comes.
        val later = cue(armedAt = at(9) - 10 * day, exposures = 1, lastExposureAt = at(12) - 2 * day, fireCount = 1)
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(later, at(12), baku))
    }

    @Test
    fun `the first fire of a cue he asked for is not second-guessed`() {
        val asked = cue(armedAt = at(11), origin = CueOrigins.EXPLICIT, exposures = 1, lastExposureAt = at(11))
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(asked, at(12), baku))
        val byTool = cue(armedAt = at(11), origin = CueOrigins.TOOL)
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(byTool, at(12), baku))
        // Its second fire goes through the forgetting test like any other.
        val again = cue(armedAt = at(11), origin = CueOrigins.EXPLICIT, fireCount = 1, lastExposureAt = at(11))
        assertTrue(LikelyForgotten.decide(again, at(12), baku) is LikelyForgotten.Decision.Silent)
    }

    @Test
    fun `an extracted cue he armed fires on its first match`() {
        // Extraction proposed it (implicit); his Arm tap set armedAt. Ilqar writes an hour later.
        val armed = cue(armedAt = at(11), origin = CueOrigins.IMPLICIT)
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(armed, at(12), baku))
        // Its second fire goes through the forgetting test like any other.
        val again = cue(armedAt = at(11), origin = CueOrigins.IMPLICIT, fireCount = 1, lastExposureAt = at(11))
        assertTrue(LikelyForgotten.decide(again, at(12), baku) is LikelyForgotten.Decision.Silent)
    }

    @Test
    fun `between 22 and 08 the reminder waits for 08 00`() {
        val asked = cue(armedAt = at(9), origin = CueOrigins.EXPLICIT)
        assertEquals(LikelyForgotten.Decision.Defer(at(8, dayOfMonth = 11)), LikelyForgotten.decide(asked, at(23, 10), baku))
        assertEquals(LikelyForgotten.Decision.Defer(at(8, dayOfMonth = 11)), LikelyForgotten.decide(asked, at(22, 0), baku))
        assertEquals(LikelyForgotten.Decision.Defer(at(8, dayOfMonth = 11)), LikelyForgotten.decide(asked, at(3, 0, dayOfMonth = 11), baku))
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(asked, at(8, 0, dayOfMonth = 11), baku))
        assertEquals(LikelyForgotten.Decision.Remind, LikelyForgotten.decide(asked, at(21, 59), baku))
    }
}

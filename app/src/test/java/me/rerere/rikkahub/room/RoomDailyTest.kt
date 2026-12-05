package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.data.db.dao.RoomConfigRow
import me.rerere.rikkahub.ui.pages.today.todayRooms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Standups, Today's minutes and the phone that only one agent drives at a time. */
class RoomDailyTest {

    @Test
    fun `a standup runs once a day, from its hour, for a few hours`() {
        val on = RoomConfig(standupHour = 8)
        assertFalse(RoomDaily.standupDue(on, hourNow = 7, today = "2026-11-17"))
        assertTrue(RoomDaily.standupDue(on, hourNow = 8, today = "2026-11-17"))
        assertTrue(RoomDaily.standupDue(on, hourNow = 11, today = "2026-11-17"))
        assertFalse("too late for a morning standup", RoomDaily.standupDue(on, hourNow = 12, today = "2026-11-17"))
        assertFalse(RoomDaily.standupDue(on.copy(lastStandupDay = "2026-11-17"), hourNow = 9, today = "2026-11-17"))
        assertFalse(RoomDaily.standupDue(RoomConfig(), hourNow = 9, today = "2026-11-17"))
        assertTrue(WakeReason.STANDUP.offersPass)
    }

    /**
     * Wave 8 (ruling 2): someone else's turn never shows the room standing, whatever it was written
     * about (an older build's standing about a standup, or one built on it). His own work rooms show
     * the last round's; a chat room shows none.
     */
    @Test
    fun `no standing ever reaches someone else's turn`() {
        val his = me.rerere.ai.ui.UIMessage.user("plan the week")
        val anchored = RoomConfig(
            lastRound = RoomRoundRecord(anchorId = his.id.toString()),
            standing = RoomStanding(open = "Sam, the dentist call is overdue", anchorId = his.id.toString()),
        )
        assertEquals("", RoomDaily.standingForTurn(anchored, social = false, othersTurn = true))
        assertTrue(RoomDaily.standingForTurn(anchored, social = false, othersTurn = false).contains("dentist"))
        assertEquals("a chat room shows none", "", RoomDaily.standingForTurn(anchored, social = true, othersTurn = false))
        assertEquals(
            "an older round's standing is not shown", "",
            RoomDaily.standingForTurn(anchored.copy(lastRound = RoomRoundRecord(anchorId = Uuid.random().toString())), social = false, othersTurn = false),
        )
    }

    @Test
    fun `a standup pass stays inside WorkManager's ten minutes`() {
        // Rooms ran one after another, each waiting up to 6 min, so two rooms due in the same hour
        // outran the worker's 10-minute window and the pass was stopped mid-round.
        val min = 60_000L
        assertEquals(6 * min, RoomDaily.standupWaitMs(0))
        assertEquals(6 * min, RoomDaily.standupWaitMs(3 * min))
        assertNull("no new room starts after 3 min", RoomDaily.standupWaitMs(4 * min))
        assertNull(RoomDaily.standupWaitMs(3 * min + 1))
        for (elapsed in 0L..(3 * min) step 15_000L) {
            val wait = RoomDaily.standupWaitMs(elapsed)!!
            assertTrue("elapsed $elapsed + wait $wait stays within 9 min", elapsed + wait <= 9 * min)
        }
    }

    @Test
    fun `room settings with minutes and a standup survive a round trip`() {
        val config = RoomConfig(standupHour = 9, lastStandupDay = "2026-11-17", minutes = RoomMinutes("2026-11-17", "Decided: Gabala (Rex)", 5))
        assertEquals(config, RoomConfig.decode(RoomConfig.encode(config)))
    }

    @Test
    fun `Today shows only today's minutes, newest first`() {
        val today = "2026-11-17"
        fun row(id: String, minutes: RoomMinutes?) = RoomConfigRow(id, "Room $id", RoomConfig.encode(RoomConfig(minutes = minutes)))
        val rooms = todayRooms(
            listOf(
                row("a", RoomMinutes(today, "old one", 10)),
                row("b", RoomMinutes("2026-11-16", "yesterday", 99)),
                row("c", null),
                row("d", RoomMinutes(today, "new one", 20)),
            ),
            today,
        )
        assertEquals(listOf("d", "a"), rooms.map { it.id })
        assertTrue(RoomDaily.minutesPrompt("Sam", "Rex: hi", listOf("- Book hotel (Juno)")).contains("- Book hotel (Juno)"))
    }

    @Test
    fun `one agent drives the phone at a time, and gives it back`() = runBlocking {
        val rex = DeviceLock.Holder(DeviceLock.keyOf(Uuid.random(), Uuid.random()), "Rex")
        val juno = DeviceLock.Holder(DeviceLock.keyOf(Uuid.random(), Uuid.random()), "Juno")
        DeviceLock.release(rex.key)
        DeviceLock.release(juno.key)
        assertNull(DeviceLock.tryTake(rex, nowMs = 1_000))
        assertNull("the holder keeps it", DeviceLock.tryTake(rex, nowMs = 2_000))
        assertEquals("Rex", DeviceLock.tryTake(juno, nowMs = 3_000)?.label)
        assertEquals("Rex", DeviceLock.take(juno, waitMs = 0, nowMs = { 3_000 })?.label)
        assertNull("a quiet holder's lease runs out", DeviceLock.tryTake(juno, nowMs = 2_000 + DeviceLock.LEASE_MS))
        DeviceLock.release(rex.key)
        assertEquals("only the holder frees it", "Juno", DeviceLock.holder.value?.label)
        DeviceLock.release(juno.key)
        assertNull(DeviceLock.holder.value)
    }
}

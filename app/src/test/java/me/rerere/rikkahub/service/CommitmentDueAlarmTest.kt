package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * T2: a to-do with a due time rings at that time. Its own exact alarm is armed when the time is
 * set and cancelled when it is done, dropped, deleted or given another time; the hourly nudge pass
 * stays as the backstop. Real in-memory Room and Robolectric's AlarmManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentDueAlarmTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore
    private val hour = 60 * 60_000L

    private val alarms get() = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)

    /** The due alarms armed now, as (commitment id, time). */
    private fun armed(): List<Pair<String?, Long>> = alarms.scheduledAlarms
        .filter { it.operation != null && shadowOf(it.operation).savedIntent.action == CronExactAlarmReceiver.ACTION_COMMITMENT_DUE }
        .map { ExactAlarmScheduler.commitmentIdFrom(shadowOf(it.operation).savedIntent) to it.triggerAtMs }

    @Before
    fun setUp() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        store = CommitmentStore(db.commitmentDao(), dueAlarms = CommitmentDueAlarms(context))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun commitmentDueAlarmScheduledAndCancelled() = runBlocking {
        val now = System.currentTimeMillis()
        val call = store.add("Call the dentist", dueAt = now + 2 * hour)
        val pay = store.add("Pay the rent", dueAt = now + 5 * hour)
        val undated = store.add("Read the contract")
        assertEquals(setOf(call to now + 2 * hour, pay to now + 5 * hour), armed().toSet())
        assertFalse("an undated to-do has no alarm", armed().any { it.first == undated })

        // Re-dated: the alarm moves.
        store.setDue(call, now + 3 * hour)
        assertEquals(now + 3 * hour, armed().single { it.first == call }.second)

        // Done, dropped, deleted: no alarm left.
        store.setStatus(call, CommitmentStatus.DONE)
        assertFalse(armed().any { it.first == call })
        val dropped = store.add("Renew the passport", dueAt = now + 6 * hour)
        store.setStatus(dropped, CommitmentStatus.DROPPED)
        assertFalse(armed().any { it.first == dropped })
        store.delete(pay)
        assertTrue("nothing is armed: ${armed()}", armed().isEmpty())

        // A date removed is an alarm removed; a snooze moves the alarm to the snooze time.
        val later = store.add("Send the invoice", dueAt = now + hour)
        store.setDue(later, null)
        assertTrue(armed().isEmpty())
        store.setDue(later, now + hour)
        store.snooze(later, now + 4 * hour)
        assertEquals(listOf(later to now + 4 * hour), armed())

        // Reopened with a time still ahead: armed again.
        store.setStatus(later, CommitmentStatus.DONE)
        store.setStatus(later, CommitmentStatus.OPEN)
        assertEquals(listOf(later to now + 4 * hour), armed())
    }

    @Test
    fun theAlarmRingsOnlyForAnOpenToDoStillDueThen() {
        val now = 1_800_000_000_000L
        fun row(status: String, due: Long?) = CommitmentEntity(id = "c", text = "t", status = status, dueAt = due, createdAt = 0, updatedAt = 0)
        assertTrue(commitmentRingsNow(row(CommitmentStatus.OPEN, now), now))
        assertTrue("an alarm Doze held back a little", commitmentRingsNow(row(CommitmentStatus.OPEN, now - 20 * 60_000L), now))
        assertFalse("given a later time since", commitmentRingsNow(row(CommitmentStatus.OPEN, now + hour), now))
        assertFalse("done", commitmentRingsNow(row(CommitmentStatus.DONE, now), now))
        assertFalse("snoozed", commitmentRingsNow(row(CommitmentStatus.SNOOZED, now + hour), now))
        assertFalse("undated", commitmentRingsNow(row(CommitmentStatus.OPEN, null), now))
        assertFalse("long past (a reboot left it)", commitmentRingsNow(row(CommitmentStatus.OPEN, now - 24 * hour), now))
    }

    @Test
    fun aTimeTheExtractorGuessedNeverRingsAtNightOneHeSetDoes() = runBlocking {
        // Fix round 1, I5: "pay the rent on Friday" came back as 00:00 and rang at midnight.
        val zone = java.time.ZoneId.systemDefault()
        val tomorrow = java.time.LocalDate.now(zone).plusDays(1)
        fun at(hour: Int, minute: Int = 0) = tomorrow.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        store.addDrafts(listOf(me.rerere.rikkahub.data.commitments.CommitmentDraft("Pay the rent to the landlord", dueAt = at(0))), sourceConversationId = null)
        val rent = db.commitmentDao().activeOnce().single().id
        assertEquals("an extracted 00:00 rings at 08:00", at(8), armed().single { it.first == rent }.second)

        val own = store.add("Take the early train", dueAt = at(6))
        assertEquals("his own 06:00 rings at 06:00", at(6), armed().single { it.first == own }.second)

        // At 08:00 the deferred ring is still on time; a guessed time late at night posts silently.
        val row = db.commitmentDao().get(rent)!!
        assertTrue(commitmentRingsNow(row, at(8), ringAt = dueRingTime(row.dueAt!!, guessed = true, zone = zone)))
        assertTrue(ringsSilently(at(23), guessed = true, zone = zone))
        assertFalse(ringsSilently(at(23), guessed = false, zone = zone))
        assertFalse(ringsSilently(at(8), guessed = true, zone = zone))
    }

    @Test
    fun aRebootArmsOpenAndSnoozedToDosDueInTheNextDayAgain() = runBlocking {
        // Fix round 1, m4: the boot receiver re-arms what the reboot cleared, snoozed rows too.
        val now = System.currentTimeMillis()
        val dao = db.commitmentDao()
        fun put(id: String, status: String, due: Long) = runBlocking {
            dao.upsert(CommitmentEntity(id = id, text = id, status = status, dueAt = due, createdAt = 0, updatedAt = 0))
        }
        put("soon", CommitmentStatus.OPEN, now + 10 * 60_000L)
        put("snoozed", CommitmentStatus.SNOOZED, now + 3 * hour)
        put("next week", CommitmentStatus.OPEN, now + 7 * 24 * hour)
        put("done", CommitmentStatus.DONE, now + hour)
        assertTrue(armed().isEmpty())
        rearmCommitmentDueAlarms(context, dao, now)
        // Rows written straight to the database carry no mark that he set the time: waking hours.
        val expected = setOf("soon" to dueRingTime(now + 10 * 60_000L, guessed = true), "snoozed" to dueRingTime(now + 3 * hour, guessed = true))
        assertEquals(expected, armed().toSet())
    }

    private val zone = java.time.ZoneId.systemDefault()
    private val tomorrow = java.time.LocalDate.now(zone).plusDays(1)
    private fun at(hour: Int) = tomorrow.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun aToDoFromBeforeThisBuildRingsInWakingHours() = runBlocking {
        // Fix round 2, N1: rows the old extractor dated "…T00:00" carry no mark at all; after the
        // update the re-arm must not ring them at midnight.
        val dao = db.commitmentDao()
        dao.upsert(CommitmentEntity(id = "rent", text = "Pay the rent", status = CommitmentStatus.OPEN, dueAt = at(0), sourceConversationId = "c1", createdAt = 0, updatedAt = 0))
        rearmCommitmentDueAlarms(context, dao, nowMs = at(0) - hour)
        assertEquals(listOf("rent" to at(8)), armed())
        assertTrue(CommitmentDueAlarms.isGuessed(context, "rent"))
    }

    @Test
    fun hisOwnTimeKeepsItsHourAndHisReDateMakesAGuessedTimeHis() = runBlocking {
        val own = store.add("Take the early train", dueAt = at(6))
        store.addDrafts(listOf(me.rerere.rikkahub.data.commitments.CommitmentDraft("Pay the rent to the landlord", dueAt = at(0))), sourceConversationId = "c1")
        val rent = db.commitmentDao().activeOnce().single { it.id != own }.id
        assertEquals(at(8), armed().single { it.first == rent }.second)

        // He moves the extracted row himself: it is his time now, and a reboot keeps it.
        store.setDue(rent, at(5))
        assertFalse(CommitmentDueAlarms.isGuessed(context, rent))
        rearmCommitmentDueAlarms(context, db.commitmentDao(), nowMs = at(0) - hour)
        assertEquals(setOf(own to at(6), rent to at(5)), armed().toSet())

        // Deleted: its mark goes with it.
        store.delete(own)
        assertTrue(CommitmentDueAlarms.isGuessed(context, own))
    }

    @Test
    fun marksWrittenAtOnceAreAllKept() {
        // Fix round 2, N7: two writers at once (his add, an extraction) must not lose a mark.
        val alarms = CommitmentDueAlarms(context)
        val n = 150
        repeat(n) { alarms.arm("b$it", at(12), guessed = false) }
        val start = java.util.concurrent.CountDownLatch(1)
        val mine = Thread { start.await(); repeat(n) { alarms.arm("a$it", at(12), guessed = false) } }
        val extracted = Thread { start.await(); repeat(n) { alarms.arm("b$it", at(12), guessed = true) } }
        mine.start(); extracted.start(); start.countDown(); mine.join(); extracted.join()
        val lostMine = (0 until n).count { CommitmentDueAlarms.isGuessed(context, "a$it") }
        val keptExtracted = (0 until n).count { !CommitmentDueAlarms.isGuessed(context, "b$it") }
        assertEquals("his marks lost", 0, lostMine)
        assertEquals("extracted rows still marked his", 0, keptExtracted)
    }

    @Test
    fun aReArmRacingHisAddNeverMovesHisTime() {
        // Fix round 3, N9: the re-arm reads a row he is just adding (not yet marked his) and is
        // about to schedule 08:00 while his add marks it and schedules 06:00. Whatever lands last
        // is the alarm (AlarmManager replaces it), and that must be his 06:00.
        val entered = java.util.concurrent.CountDownLatch(1)
        val landed = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val alarms = CommitmentDueAlarms(context) { _, ringAt ->
            if (ringAt == at(8)) {
                entered.countDown()
                Thread.sleep(300)
            }
            landed += ringAt
        }
        val rearm = Thread { alarms.arm("rent", at(6)) }
        rearm.start()
        // A regression that stops a guessed 06:00 becoming 08:00 fails here, not hangs.
        assertTrue("the re-arm reached its 08:00", entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val his = Thread { alarms.arm("rent", at(6), guessed = false) }
        his.start()
        his.join()
        rearm.join()
        assertEquals("his own time lands last: $landed", at(6), landed.last())
    }
}

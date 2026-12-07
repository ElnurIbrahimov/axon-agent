package me.rerere.rikkahub.workflow.trigger

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract
import androidx.work.WorkInfo
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A new process starts with no memory of what it armed, so its first sync sees every
 * time-based workflow as new. That sync used to enqueue with REPLACE, which cancelled the
 * workflow's fire if it happened to be running right then (the worker wakes the process, the
 * registry starts, its first sync replaces the very worker that woke it). Real WorkManager here:
 * the policies and states are WorkManager's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TimeTriggerColdStartTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val noFire = TriggerFireCallback { _, _ -> }

    @Before
    fun setUp() {
        TestWorkManager.init(context)
    }

    @After
    fun tearDown() {
        TestWorkManager.shutdown(context)
    }

    private fun workflow(trigger: TriggerSpec, id: String = "wf1") = WorkflowDefinition(
        id = id,
        name = "test",
        trigger = trigger,
        actions = listOf(WorkflowAction(tool = "noop", args = JsonObject(emptyMap()))),
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private fun runningIds(name: String) =
        TestWorkManager.infos(context, name).filter { it.state == WorkInfo.State.RUNNING }.map { it.id }

    @Test
    fun `a cold sync keeps a daily workflow's running fire`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(timeOfDay = "09:00"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)
        TestWorkManager.runPending(context, name)
        val running = runningIds(name)
        assertEquals("precondition: the fire is running", 1, running.size)

        // A new process: a fresh family that has never seen this workflow.
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)

        assertEquals("the running fire must survive the cold sync", running, runningIds(name))
        assertEquals(1, TestWorkManager.infos(context, name).size)
    }

    @Test
    fun `a cold sync keeps a cron workflow's running one-shot fire`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(cron = "0 9 * * 1"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)
        TestWorkManager.runPending(context, name)
        val running = runningIds(name)
        assertEquals(1, running.size)

        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)

        assertEquals(running, runningIds(name))
    }

    @Test
    fun `an edit that leaves the schedule alone keeps the running fire`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(timeOfDay = "09:00"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        val family = TimeCronTriggerFamily(context, scope)
        family.sync(listOf(wf), noFire)
        TestWorkManager.runPending(context, name)
        val running = runningIds(name)

        family.sync(listOf(wf.copy(name = "renamed", updatedAtMs = 2L)), noFire)

        assertEquals(running, runningIds(name))
    }

    @Test
    fun `a changed schedule replaces the armed work`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(timeOfDay = "09:00"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        val family = TimeCronTriggerFamily(context, scope)
        family.sync(listOf(wf), noFire)
        TestWorkManager.runPending(context, name)
        val old = runningIds(name).single()

        family.sync(listOf(wf.copy(trigger = TriggerSpec.TimeCron(timeOfDay = "10:00"), updatedAtMs = 2L)), noFire)

        val infos = TestWorkManager.infos(context, name)
        assertTrue("the old fire was cancelled", infos.none { it.id == old && !it.state.isFinished })
        val armed = infos.single { it.state == WorkInfo.State.ENQUEUED }
        assertNotEquals(old, armed.id)
    }

    @Test
    fun `a cancelled fire unwinds instead of re-arming the chain`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(cron = "0 9 * * 1"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        val family = TimeCronTriggerFamily(context, scope)
        family.sync(listOf(wf), TriggerFireCallback { _, _ -> throw CancellationException("worker stopped") })
        TestWorkManager.runPending(context, name)
        val before = TestWorkManager.infos(context, name).map { it.id to it.state }

        try {
            family.onWorkerFired(wf.id)
            fail("the worker's cancellation must reach the worker")
        } catch (_: CancellationException) {
        }

        assertEquals("nothing new was armed", before, TestWorkManager.infos(context, name).map { it.id to it.state })
    }

    @Test
    fun `a failed fire still re-arms the one-shot chain`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(cron = "0 9 * * 1"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        val family = TimeCronTriggerFamily(context, scope)
        family.sync(listOf(wf), TriggerFireCallback { _, _ -> error("engine failed") })
        TestWorkManager.runPending(context, name)
        val old = runningIds(name).single()

        family.onWorkerFired(wf.id)

        val next = TestWorkManager.infos(context, name).single { it.state == WorkInfo.State.ENQUEUED }
        assertNotEquals(old, next.id)
    }

    @Test
    fun `a weekday workflow woken late on a day off skips that day and stays armed`() = runBlocking {
        // The phone was off at its time, so the overdue fire ran on a day the workflow is not
        // allowed. That fire returned before re-arming, and the workflow never ran again.
        // The allowed day is three days ahead, so neither today nor a midnight during the test matches.
        val zone = java.time.ZoneId.of("Europe/Berlin")
        val allowed = java.time.ZonedDateTime.now(zone).plusDays(3).dayOfWeek.value
        val wf = workflow(TriggerSpec.TimeCron(timeOfDay = "09:00", daysOfWeek = listOf(allowed), timezone = "Europe/Berlin"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        var fires = 0
        val family = TimeCronTriggerFamily(context, scope)
        family.sync(listOf(wf), TriggerFireCallback { _, _ -> fires++ })
        TestWorkManager.runPending(context, name)
        val old = runningIds(name).single()

        family.onWorkerFired(wf.id)

        assertEquals("not an allowed day: the steps do not run", 0, fires)
        val next = TestWorkManager.infos(context, name).single { it.state == WorkInfo.State.ENQUEUED }
        assertNotEquals("the next allowed day is armed", old, next.id)
    }

    @Test
    fun `a calendar scan whose workflow is gone cancels itself`() = runBlocking {
        // A scan left behind by a restore or a kill (the workflow deleted or switched off while
        // the app was not running) woke every 15 minutes for nothing, forever.
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10), id = "gone")
        val name = CalendarSoonTriggerFamily.workName(wf.id)
        CalendarSoonTriggerFamily(context, scope).sync(listOf(wf), noFire)
        assertTrue("precondition: the scan is armed", TestWorkManager.infos(context, name).any { !it.state.isFinished })

        // A new process whose registry does not know the workflow, and no stored row for it.
        CalendarSoonTriggerFamily(context, scope, lookup = { null }).onWorkerFired(wf.id)

        val infos = TestWorkManager.infos(context, name)
        assertTrue("the scan ends cancelled: ${infos.map { it.state }}", infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `a calendar scan keeps going when its workflow cannot be read`() = runBlocking {
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10), id = "unreadable")
        val name = CalendarSoonTriggerFamily.workName(wf.id)
        CalendarSoonTriggerFamily(context, scope).sync(listOf(wf), noFire)

        // A database error is not a deleted workflow: the next scan tries again.
        CalendarSoonTriggerFamily(context, scope, lookup = { throw java.io.IOException("disk busy") }).onWorkerFired(wf.id)

        assertTrue("the scan stays armed", TestWorkManager.infos(context, name).any { !it.state.isFinished })
    }

    @Test
    fun `a cold sync keeps a calendar workflow's running scan`() = runBlocking {
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10))
        val name = CalendarSoonTriggerFamily.workName(wf.id)
        CalendarSoonTriggerFamily(context, scope).sync(listOf(wf), noFire)
        val running = runningIds(name)
        assertEquals("the scan has no delay, so it runs at once", 1, running.size)

        CalendarSoonTriggerFamily(context, scope).sync(listOf(wf), noFire)
        val family = CalendarSoonTriggerFamily(context, scope)
        family.sync(listOf(wf), noFire)
        family.sync(listOf(wf.copy(trigger = TriggerSpec.CalendarEventSoon(minutesBefore = 30), updatedAtMs = 2L)), noFire)

        assertEquals(running, runningIds(name))
    }

    @Test
    fun `a calendar event is marked seen only after its fire went through`() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALENDAR)
        Robolectric.setupContentProvider(OneEventCalendar::class.java, CalendarContract.AUTHORITY)
        OneEventCalendar.beginMs = System.currentTimeMillis() + 5 * 60_000L
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10))
        val family = CalendarSoonTriggerFamily(context, scope)
        var fires = 0

        family.sync(listOf(wf), TriggerFireCallback { _, _ -> fires++; error("engine failed") })
        family.onWorkerFired(wf.id)
        family.onWorkerFired(wf.id)
        assertEquals("a failed fire leaves the event eligible for the next scan", 2, fires)

        family.sync(listOf(wf), TriggerFireCallback { _, _ -> fires++; throw CancellationException("stopped") })
        try {
            family.onWorkerFired(wf.id)
            fail("the cancellation must propagate")
        } catch (_: CancellationException) {
        }
        assertEquals(3, fires)

        family.sync(listOf(wf), TriggerFireCallback { _, _ -> fires++ })
        family.onWorkerFired(wf.id)
        family.onWorkerFired(wf.id)
        assertEquals("after a fire that went through, the event never fires again", 4, fires)
        assertTrue(CalendarSoonSeenStore(context).keys().isNotEmpty())
    }

    @Test
    fun `a calendar event is claimed once, and a forgotten claim can be taken again`() {
        val store = CalendarSoonSeenStore(context)
        val key = "7@${System.currentTimeMillis() + 5 * 60_000L}"

        assertTrue(store.claim("wf", key))
        assertEquals(false, store.claim("wf", key))
        assertTrue("another workflow has its own claim", store.claim("other", key))
        store.forget("wf", key)
        assertTrue(store.claim("wf", key))
    }

    @Test
    fun `two scans at the same moment fire a calendar event once`() = runBlocking {
        // The 15-minute scan and the one-shot wake-up can run together; both read "not seen"
        // before either fire finished, so the workflow ran twice.
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALENDAR)
        Robolectric.setupContentProvider(OneEventCalendar::class.java, CalendarContract.AUTHORITY)
        OneEventCalendar.beginMs = System.currentTimeMillis() + 5 * 60_000L
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10))
        val family = CalendarSoonTriggerFamily(context, scope)
        val fires = java.util.concurrent.atomic.AtomicInteger()
        family.sync(listOf(wf), TriggerFireCallback { _, _ -> fires.incrementAndGet(); kotlinx.coroutines.delay(300) })

        kotlinx.coroutines.coroutineScope {
            repeat(2) { launch(Dispatchers.Default) { family.onWorkerFired(wf.id) } }
        }

        assertEquals(1, fires.get())
    }

    @Test
    fun `a daily workflow is armed for its next local time, not on a 24-hour repeat`() = runBlocking {
        // A 24-hour periodic request drifts with WorkManager's flex and keeps its UTC length
        // across a DST change, so "every day at 09:00" in Berlin fired at 10:00 all summer.
        val spec = TriggerSpec.TimeCron(timeOfDay = "09:00", timezone = "Europe/Berlin")
        val wf = workflow(spec)
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)

        val armed = TestWorkManager.infos(context, TimeCronTriggerFamily.workName(wf.id)).single()
        assertEquals("a one-shot recomputed at every fire", null, armed.periodicityInfo)
        val expected = TimeCronTriggerFamily.computeNextFireMs(spec, java.time.ZoneId.of("Europe/Berlin"), System.currentTimeMillis()) -
            System.currentTimeMillis()
        assertTrue("delay ${armed.initialDelayMillis} vs $expected", kotlin.math.abs(armed.initialDelayMillis - expected) < 60_000L)
    }

    @Test
    fun `daily and weekly cron land on local midnight across the March change`() {
        val berlin = java.time.ZoneId.of("Europe/Berlin")
        // Noon on the first summer-time day; the clocks went forward at 02:00 that morning.
        val now = java.time.ZonedDateTime.of(2026, 3, 29, 12, 0, 0, 0, berlin).toInstant().toEpochMilli()
        val daily = TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = "@daily"), berlin, now)
        assertEquals(java.time.ZonedDateTime.of(2026, 3, 30, 0, 0, 0, 0, berlin).toInstant().toEpochMilli(), daily)
        val weekly = TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = "@weekly"), berlin, now)
        assertEquals("the next Sunday 00:00", java.time.ZonedDateTime.of(2026, 4, 5, 0, 0, 0, 0, berlin).toInstant().toEpochMilli(), weekly)
    }

    @Test
    fun `a time zone change re-arms a daily workflow for the new local time`() = runBlocking {
        // A clock or zone change re-armed scheduled jobs but not workflows: after flying from
        // London to Tokyo, "every day at 09:00" kept firing at 09:00 London time.
        val original = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val spec = TriggerSpec.TimeCron(timeOfDay = "09:00")
            val wf = workflow(spec)
            val family = TimeCronTriggerFamily(context, scope)
            family.sync(listOf(wf), noFire)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))

            family.rearmWallClock()

            val armed = TestWorkManager.infos(context, TimeCronTriggerFamily.workName(wf.id)).single { it.state == WorkInfo.State.ENQUEUED }
            val now = System.currentTimeMillis()
            val expected = TimeCronTriggerFamily.computeNextFireMs(spec, java.time.ZoneId.of("Asia/Tokyo"), now) - now
            assertTrue("delay ${armed.initialDelayMillis} vs $expected", kotlin.math.abs(armed.initialDelayMillis - expected) < 60_000L)
        } finally {
            java.util.TimeZone.setDefault(original)
        }
    }

    @Test
    fun `a daily workflow also arms an exact alarm for its fire time`() = runBlocking {
        // WorkManager's one-shot is inexact: Doze can hold "every day at 07:30" back by many
        // minutes. Scheduled jobs already pair theirs with an exact alarm; workflows did not.
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val spec = TriggerSpec.TimeCron(timeOfDay = "07:30")
        val wf = workflow(spec)
        val before = System.currentTimeMillis()
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)

        val alarms = shadowOf(context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager).scheduledAlarms
        val expected = TimeCronTriggerFamily.computeNextFireMs(spec, java.time.ZoneId.systemDefault(), before)
        assertEquals(listOf(expected), alarms.map { it.triggerAtMs })
    }

    @Test
    fun `only the alarm for the armed slot fires the workflow, at once`() = runBlocking {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val spec = TriggerSpec.TimeCron(timeOfDay = "07:30")
        val wf = workflow(spec)
        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)
        val alarms = me.rerere.rikkahub.service.ExactAlarmScheduler
        val slot = TimeCronTriggerFamily.computeNextFireMs(spec, java.time.ZoneId.systemDefault(), System.currentTimeMillis())

        assertEquals(null, alarms.armedWorkflowFor(context, alarms.workflowAlarm(context, wf.id, slot - 24 * 60 * 60_000L)))
        assertEquals(wf.id, alarms.armedWorkflowFor(context, alarms.workflowAlarm(context, wf.id, slot)))

        TimeCronTriggerFamily.fireNow(context, wf.id)
        val armed = TestWorkManager.infos(context, TimeCronTriggerFamily.workName(wf.id)).filter { !it.state.isFinished }
        assertEquals("the inexact request is replaced by an immediate one", listOf(0L), armed.map { it.initialDelayMillis })
    }

    @Test
    fun `an older build's 24-hour repeat is replaced at the next start`() = runBlocking {
        val wf = workflow(TriggerSpec.TimeCron(timeOfDay = "09:00"))
        val name = TimeCronTriggerFamily.workName(wf.id)
        androidx.work.WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            name,
            androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            androidx.work.PeriodicWorkRequestBuilder<WorkflowTimeCronWorker>(24, java.util.concurrent.TimeUnit.HOURS)
                .setInitialDelay(3, java.util.concurrent.TimeUnit.HOURS) // armed for the next 09:00, as the old code did
                .setInputData(androidx.work.workDataOf(TimeCronTriggerFamily.KEY_WORKFLOW_ID to wf.id))
                .build(),
        ).result.get()

        TimeCronTriggerFamily(context, scope).sync(listOf(wf), noFire)

        val live = TestWorkManager.infos(context, name).filter { !it.state.isFinished }
        assertEquals(1, live.size)
        assertEquals("the legacy repeat is gone", null, live.single().periodicityInfo)
    }

    @Test
    fun `two calendar workflows both fire for the same event`() = runBlocking {
        // The fire-once mark was per event, not per workflow: whichever workflow scanned
        // first marked the event, and every other calendar workflow skipped it.
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALENDAR)
        Robolectric.setupContentProvider(OneEventCalendar::class.java, CalendarContract.AUTHORITY)
        OneEventCalendar.beginMs = System.currentTimeMillis() + 5 * 60_000L
        val first = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10), id = "wf1")
        val second = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10), id = "wf2")
        val fired = mutableListOf<String>()
        val family = CalendarSoonTriggerFamily(context, scope)
        family.sync(listOf(first, second), TriggerFireCallback { id, _ -> fired += id })

        family.onWorkerFired("wf1")
        family.onWorkerFired("wf2")
        family.onWorkerFired("wf1")

        assertEquals(listOf("wf1", "wf2"), fired)
    }

    @Test
    fun `an event between two scans gets its own wake-up at fire time`() = runBlocking {
        // The scan runs every 15 minutes and only looked minutesBefore ahead, so with 10
        // minutes before, an event starting 12 minutes after a scan was outside that scan's
        // window and already started at the next: about a third of events never fired.
        shadowOf(context).grantPermissions(Manifest.permission.READ_CALENDAR)
        Robolectric.setupContentProvider(OneEventCalendar::class.java, CalendarContract.AUTHORITY)
        OneEventCalendar.beginMs = System.currentTimeMillis() + 20 * 60_000L
        val wf = workflow(TriggerSpec.CalendarEventSoon(minutesBefore = 10))
        val fired = mutableListOf<String>()
        val family = CalendarSoonTriggerFamily(context, scope)
        family.sync(listOf(wf), TriggerFireCallback { id, _ -> fired += id })

        family.onWorkerFired(wf.id)

        assertEquals("not due yet", emptyList<String>(), fired)
        val wake = TestWorkManager.infos(context, "wf_calendar_soon_at_${wf.id}").single { it.state == WorkInfo.State.ENQUEUED }
        val tenMinutes = 10 * 60_000L
        assertTrue("wakes when the event is 10 minutes away: ${wake.initialDelayMillis}", wake.initialDelayMillis in (tenMinutes - 60_000L)..tenMinutes)
    }

    /** One upcoming event, the minimum a calendar_soon scan needs to find something due. */
    class OneEventCalendar : ContentProvider() {
        companion object {
            @Volatile var beginMs = 0L
        }

        override fun onCreate() = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(
            arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN, CalendarContract.Instances.TITLE),
        ).apply { addRow(arrayOf<Any>(7L, beginMs, "Standup")) }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}

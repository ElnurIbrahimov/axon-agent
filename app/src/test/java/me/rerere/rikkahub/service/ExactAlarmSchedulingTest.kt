package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * Audit 2026-10-18 P1.3.2 - one-shot scheduled jobs also arm an exact alarm; periodic cron
 * stays on WorkManager. Android AlarmManager is device-bound, so the contract is pinned at
 * source level plus the pure decision function.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExactAlarmSchedulingTest {

    @Test
    fun `two jobs whose ids share a hash keep their own alarms`() {
        // The alarm was told apart only by a request code from the id's hash: "Aa" and "BB"
        // hash alike, so arming one replaced the other's alarm and only one job fired.
        val context = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        val at = System.currentTimeMillis() + 60 * 60_000L
        assertEquals("Aa".hashCode(), "BB".hashCode())

        assertTrue(ExactAlarmScheduler.schedule(context, "Aa", at))
        assertTrue(ExactAlarmScheduler.schedule(context, "BB", at + 60_000L))
        assertEquals(2, alarms.scheduledAlarms.size)

        ExactAlarmScheduler.cancel(context, "Aa")
        assertEquals(listOf(at + 60_000L), alarms.scheduledAlarms.map { it.triggerAtMs })
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `future one-shots and hourly-or-slower jobs use exact alarms`() {
        val hour = 60 * 60_000L
        assertTrue("one-shot", ExactAlarmScheduler.shouldUseExactAlarm(1_000L, 500L, cadenceMs = null))
        assertTrue("daily brief", ExactAlarmScheduler.shouldUseExactAlarm(1_000L, 500L, cadenceMs = 24 * hour))
        assertTrue("hourly", ExactAlarmScheduler.shouldUseExactAlarm(1_000L, 500L, cadenceMs = hour))
        assertFalse("every 15 minutes stays on WorkManager", ExactAlarmScheduler.shouldUseExactAlarm(1_000L, 500L, cadenceMs = hour / 4))
        assertFalse("past fire needs no alarm", ExactAlarmScheduler.shouldUseExactAlarm(500L, 1_000L, cadenceMs = null))
        assertFalse("equal time is not future", ExactAlarmScheduler.shouldUseExactAlarm(1_000L, 1_000L, cadenceMs = null))
    }

    @Test
    fun `the scheduler arms exact alarms for one-shot jobs and keeps the WorkManager fallback`() {
        val scheduler = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/CronJobScheduler.kt",
        ).readText().replace("\r\n", "\n")
        val scheduleBody = scheduler.substringAfter("suspend fun schedule(job: ScheduledJobEntity")
            .substringBefore("fun triggerNaturalFireNow(")
        assertTrue("the normal WorkManager request is still enqueued", scheduleBody.contains("enqueueUniqueWork(workNameFor(job.id)"))
        assertTrue("scheduled fires arm an exact alarm", scheduleBody.contains("ExactAlarmScheduler.shouldUseExactAlarm("))
        assertTrue(scheduleBody.contains("ExactAlarmScheduler.schedule(context, job.id, fireAtMs)"))
        assertTrue("re-arm/编辑 cancels a stale alarm", scheduleBody.contains("ExactAlarmScheduler.cancel(context, job.id)"))
        assertTrue("cancel() disarms the alarm", scheduler.contains("ExactAlarmScheduler.cancel(context, jobId)"))
        assertTrue("the exact-alarm path enqueues the natural fire", scheduler.contains("fun triggerNaturalFireNow(jobId: String)"))
        assertTrue("the pure DST-safe cron math is unchanged", scheduler.contains("CronExpressionParser.nextExecution(cron, basisZdt)"))

        val alarms = repoFile("app/src/main/java/me/rerere/rikkahub/service/ExactAlarmScheduler.kt").readText().replace("\r\n", "\n")
        assertTrue(alarms.contains("setExactAndAllowWhileIdle("))
        assertTrue("permission is checked before arming", alarms.contains("canScheduleExactAlarms(context)"))
        assertTrue(alarms.contains("AlarmManager.RTC_WAKEUP"))
        assertTrue("notification-free explicit PendingIntent", alarms.contains("PendingIntent.FLAG_IMMUTABLE"))

        val receiver = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/CronExactAlarmReceiver.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(receiver.contains("scheduler.triggerNaturalFireNow(jobId)"))
        assertTrue(receiver.contains("ACTION_EXACT_ALARM"))

        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "SCHEDULE_EXACT_ALARM must be declared",
            manifest.contains("android.permission.SCHEDULE_EXACT_ALARM"),
        )
        assertTrue(manifest.contains(".service.CronExactAlarmReceiver"))
        val receiverBlock = manifest.substringAfter(".service.CronExactAlarmReceiver").take(120)
        assertTrue("the alarm receiver must not be exported", receiverBlock.contains("android:exported=\"false\""))
    }
}

package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * Wave 4 (C2 wiring): the Snooze button itself, through ChatNotificationActionReceiver. A Snooze
 * tapped at 21:30 moves his to-do, and its alarm, to 08:00 the next morning.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentSnoozeActionTest {

    private var rig: ChatEngineRig? = null
    private val clock = ChatNotificationActionReceiver.nowMs

    @After
    fun tearDown() {
        ChatNotificationActionReceiver.nowMs = clock
        rig?.close()
    }

    @Test
    fun `Snooze at 21 30 from the notification rings at 08 00`() {
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val rig = ChatEngineRig().also { rig = it }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val evening = today.atTime(21, 30).atZone(zone).toInstant().toEpochMilli()
        val morning = today.plusDays(1).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        ChatNotificationActionReceiver.nowMs = { evening }
        val id = rig.drive { rig.koin.get<CommitmentStore>().add("Call Ilqar", dueAt = evening, nowMs = evening - 60_000) }

        rig.app.registerReceiver(
            ChatNotificationActionReceiver(),
            IntentFilter(ChatNotificationActionReceiver.ACTION_COMMITMENT_SNOOZE),
            Context.RECEIVER_NOT_EXPORTED,
        )
        rig.app.sendBroadcast(
            Intent(ChatNotificationActionReceiver.ACTION_COMMITMENT_SNOOZE)
                .setPackage(rig.app.packageName)
                .putExtra(ChatNotificationActionReceiver.EXTRA_COMMITMENT_ID, id),
        )
        shadowOf(Looper.getMainLooper()).idle()

        val row = rig.awaitValue {
            rig.drive { rig.koin.get<CommitmentDao>().get(id) }?.takeIf { it.status == CommitmentStatus.SNOOZED }
        }
        assertEquals("snoozed to the next 08:00, not 00:30", morning, row.dueAt)
        // CommitmentStore.snooze writes the row, then re-arms the alarm, in the receiver's coroutine:
        // the row can read snoozed before arm() has run (verify-fast 47590807530 saw only the 21:30
        // alarm here), so wait for the alarm as well.
        val alarmManager = shadowOf(rig.app.getSystemService(AlarmManager::class.java))
        rig.awaitValue(what = { "no alarm at $morning: ${alarmManager.scheduledAlarms.map { it.triggerAtMs }}" }) {
            alarmManager.scheduledAlarms.firstOrNull { it.triggerAtMs == morning }
        }
    }
}

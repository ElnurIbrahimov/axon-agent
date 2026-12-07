package me.rerere.rikkahub.service

import android.app.Application
import androidx.work.WorkInfo
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The rooms' hourly standup check woke the phone every hour even when no room had a standup.
 * It is now armed only while some room has one: the app start asks the rooms (locked ones too)
 * and cancels the check when none has, and switching a standup on in a room arms it at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomStandupArmingTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
        TestWorkManager.shutdown(context)
        LockedChats.resetForTest()
    }

    private fun newRig(): ChatEngineRig = ChatEngineRig().also { rig = it }

    private fun standupWork(): List<WorkInfo> = TestWorkManager.infos(context, "room-standup")

    /** One live request (the test WorkManager starts a periodic request at once, so it may be running). */
    private fun armedOnce(): Boolean = standupWork().let { infos -> infos.size == 1 && !infos.single().state.isFinished }

    /** A saved room; a null [standupHour] leaves its standup off. */
    private fun ChatEngineRig.room(standupHour: Int?): Uuid {
        val id = newChat(listOf(UIMessage.user("plan the trip to the coast"), UIMessage.assistant("On it.")))
        drive {
            service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, roomConfig = c.roomConfig.copy(standupHour = standupHour))
            }
            service.saveConversation(id, service.getConversationFlow(id).value)
        }
        return id
    }

    @Test
    fun `only a room with a standup set keeps the check, a locked one included`() {
        val rig = newRig()
        assertFalse("no rooms at all", rig.drive { rig.repo.anyRoomStandup() })
        rig.newChat(listOf(UIMessage.user("hello Sam"), UIMessage.assistant("Hi!")))
        rig.room(standupHour = null)
        assertFalse("a plain chat and a room with its standup off", rig.drive { rig.repo.anyRoomStandup() })

        val withStandup = rig.room(standupHour = 8)
        assertTrue(rig.drive { rig.repo.anyRoomStandup() })

        // Locked, the room is left out of the worker's pass, but unlocked later it must find the
        // check already armed.
        LockedChats.replace(setOf(withStandup.toString()))
        assertTrue(rig.drive { rig.repo.roomConfigs() }.none { it.first == withStandup.toString() })
        assertTrue("a locked room's standup still counts", rig.drive { rig.repo.anyRoomStandup() })
    }

    @Test
    fun `switching a standup on arms the hourly check, nothing else does`() {
        TestWorkManager.init(context)
        val off = RoomConfig()
        val on = RoomConfig(standupHour = 8)

        assertFalse("another setting", RoomStandupWorker.armIfTurnedOn(context, off, off.copy(purpose = "Leonie's garden plans")))
        assertFalse("switched off", RoomStandupWorker.armIfTurnedOn(context, on, off))
        assertFalse("already on, only the hour moved", RoomStandupWorker.armIfTurnedOn(context, on, on.copy(standupHour = 9)))
        assertTrue("nothing armed yet: ${standupWork().map { it.state }}", standupWork().isEmpty())

        assertTrue(RoomStandupWorker.armIfTurnedOn(context, off, on))
        assertTrue("armed once: ${standupWork().map { it.state }}", armedOnce())

        // A second room switched on keeps the one hourly check (KEEP), not a second one.
        assertTrue(RoomStandupWorker.armIfTurnedOn(context, off, on.copy(standupHour = 7)))
        assertTrue("armed once: ${standupWork().map { it.state }}", armedOnce())
    }

    @Test
    fun `with no standup left the app start's cancel ends the hourly check`() {
        TestWorkManager.init(context)
        RoomStandupWorker.schedule(context)
        assertTrue("armed once: ${standupWork().map { it.state }}", armedOnce())

        RoomStandupWorker.cancel(context)

        val infos = standupWork()
        assertTrue("the check ends cancelled: ${infos.map { it.state }}", infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED })
    }
}

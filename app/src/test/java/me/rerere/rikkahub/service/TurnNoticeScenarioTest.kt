package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.AppForeground
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/**
 * What a turn puts in the notification shade while he is elsewhere: its progress, a question that
 * waits for him, "done"; and the unread dot. A notice the phone refuses never costs him the reply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnNoticeScenarioTest {

    private var rig: ChatEngineRig? = null
    private val foreground = AppForeground()

    @Before
    fun setUp() {
        foreground.set(inFront = false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        RefusingShade.refusesProgress = false
        RefusingShade.refused.set(0)
    }

    @After
    fun tearDown() {
        rig?.close()
        foreground.restore()
    }

    /** A shade that throws on a progress notice, as a phone does for one it finds malformed. */
    @Implements(NotificationManager::class)
    class RefusingShade : ShadowNotificationManager() {
        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification?) {
            if (refusesProgress && notification?.channelId == CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID) {
                refused.incrementAndGet()
                throw IllegalStateException("bad notification")
            }
            super.notify(tag, id, notification)
        }

        companion object {
            @Volatile var refusesProgress = false
            val refused = AtomicInteger()
        }
    }

    private fun newRig(tools: List<Tool> = emptyList(), progress: Boolean = false, more: (Settings) -> Settings = { it }) =
        ChatEngineRig(tools) { s ->
            more(
                s.copy(
                    displaySetting = s.displaySetting.copy(
                        enableNotificationOnMessageGeneration = true,
                        enableLiveUpdateNotification = progress,
                    ),
                ),
            )
        }.also { rig = it }

    private fun ChatEngineRig.shade(): List<StatusBarNotification> =
        app.getSystemService(NotificationManager::class.java).activeNotifications.toList()

    private fun ChatEngineRig.progress(): StatusBarNotification? =
        shade().singleOrNull { it.notification.channelId == CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID }

    private fun StatusBarNotification.says(extra: String): String? = notification.extras.getCharSequence(extra)?.toString()

    private fun StatusBarNotification.buttons(): List<String> = notification.actions.orEmpty().map { it.title.toString() }

    /** The one notice in the shade, which is a finished or a waiting chat's, not its progress. */
    private fun ChatEngineRig.notice(): StatusBarNotification =
        shade().single().also { assertEquals(CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID, it.notification.channelId) }

    // ---- "done", or the question that waits ----

    @Test
    fun `a finished reply is announced when he is elsewhere, and the chat reads as unread`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("The ferry leaves at nine."))
        val id = rig.newChat()

        rig.send(id, "When does the ferry leave?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val notice = rig.notice()
        assertEquals("from the model that answered", "Rig model", notice.says(Notification.EXTRA_TITLE))
        assertEquals("The ferry leaves at nine.", notice.says(Notification.EXTRA_TEXT))
        assertEquals(listOf(rig.app.getString(R.string.chat_notification_reply)), notice.buttons())
        val marks = rig.awaitValue { rig.drive { rig.repo.readMarks(id) }?.takeIf { it.replyDoneAt > 0 } }
        assertTrue("unread", marks.replyDoneAt > marks.lastReadAt)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a call that waits for him is announced as a question, and the done notice takes its place`() {
        val note = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = newRig(listOf(note), progress = true)
        val asking = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "call-1", toolName = "send_note", input = """{"to":"Dana"}""")),
        )
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Reply(asking, pauseAfterChunk = 3), reply("Sent."))
        val id = rig.newChat()

        rig.send(id, "send it")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        // While the call is written the turn shows its progress, which cannot be swiped away.
        rig.awaitValue { rig.progress() }
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        rig.awaitIdle(id)

        // The only one left: the progress went when the turn stopped to ask.
        val question = rig.notice()
        val asks = question.says(Notification.EXTRA_TEXT).orEmpty()
        assertTrue(asks, asks.startsWith(rig.app.getString(R.string.setting_mcp_page_needs_approval)))
        assertEquals(
            listOf(rig.app.getString(R.string.notif_action_approve), rig.app.getString(R.string.notif_action_deny)),
            question.buttons(),
        )
        assertEquals("a chat that waits for him has no finished reply", 0L, rig.drive { rig.repo.readMarks(id) }!!.replyDoneAt)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText().endsWith("Sent.") }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val done = rig.notice()
        assertEquals("in the question's place", question.id, done.id)
        assertEquals(listOf(rig.app.getString(R.string.chat_notification_reply)), done.buttons())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stopped or failed turn is not announced as done`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("The ferry leaves at nine.", pauseAfterChunk = 1))
        val stopped = rig.newChat()
        rig.send(stopped, "When does the ferry leave?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.drive { rig.service.stopGeneration(stopped) }
        rig.awaitIdle(stopped, timeoutMs = 10_000)
        assertEquals("stopped", 0, rig.shade().size)

        rig.provider.script(MODEL_ID, fail("the provider refused the request"))
        val failed = rig.newChat()
        rig.send(failed, "When does the ferry leave?")
        rig.awaitIdle(failed, timeoutMs = 10_000)
        assertEquals("failed", 0, rig.shade().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with the app in front nothing is announced, and only the chat on screen reads as read`() {
        val rig = newRig(progress = true)
        rig.provider.script(MODEL_ID, reply("At nine."), reply("At ten."))
        val shown = rig.newChat()
        val other = rig.newChat()
        // The engine watches the process from here on.
        rig.service.setConversationOnScreen(shown, onScreen = true)
        foreground.set(inFront = true)
        rig.awaitValue { rig.service.isForeground.value.takeIf { it } }

        rig.send(shown, "When does the ferry leave?")
        rig.awaitIdle(shown, timeoutMs = 10_000)
        rig.send(other, "And the next one?")
        rig.awaitIdle(other, timeoutMs = 10_000)

        assertEquals(0, rig.shade().size)
        val seen = rig.awaitValue { rig.drive { rig.repo.readMarks(shown) }?.takeIf { it.replyDoneAt > 0 } }
        assertTrue("he watched it arrive", seen.lastReadAt >= seen.replyDoneAt)
        val unseen = rig.awaitValue { rig.drive { rig.repo.readMarks(other) }?.takeIf { it.replyDoneAt > 0 } }
        assertTrue("this one he has not opened", unseen.lastReadAt < unseen.replyDoneAt)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- progress ----

    @Test
    fun `a reply being written shows its progress, and the done notice replaces it`() {
        val rig = newRig(progress = true)
        rig.provider.script(MODEL_ID, reply("The ferry leaves at nine.", pauseAfterChunk = 1))
        val id = rig.newChat()

        rig.send(id, "When does the ferry leave?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        val progress = rig.awaitValue { rig.progress() }

        // How much of the reply it holds depends on the machine: it is posted at most every 750 ms.
        assertEquals("Rig model", progress.says(Notification.EXTRA_TITLE))
        assertEquals("one tap stops it", listOf(rig.app.getString(R.string.stop)), progress.buttons())
        assertTrue("it cannot be swiped away", progress.isOngoing)

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertNull("the progress went with the reply", rig.progress())
        assertEquals("The ferry leaves at nine.", rig.notice().says(Notification.EXTRA_TEXT))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room shows one progress notice, with who is answering`() {
        val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
        val rex = Assistant(name = "Rex", chatModelId = rexModel.id)
        val rig = newRig(progress = true) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + rexModel) },
                assistants = s.assistants + rex,
            )
        }
        rig.provider.script(rexModel.modelId, reply("The 9:40, it is the fast one.", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.openRoom(id, listOf(rex.id))

        rig.send(id, "@Rex which train?")
        rig.awaitGate(rig.provider.gate(rexModel.modelId, 1))
        val progress = rig.awaitValue { rig.progress() }

        assertEquals(rig.app.getString(R.string.notification_room_answering, "Rex"), progress.says(Notification.EXTRA_TITLE))
        assertEquals("in which room", "Weekend", progress.says(Notification.EXTRA_SUB_TEXT))
        assertEquals("one tap stops the round", listOf(rig.app.getString(R.string.stop)), progress.buttons())

        rig.provider.gate(rexModel.modelId, 1).release()
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertNull(rig.progress())
        val done = rig.notice()
        assertEquals(rig.app.getString(R.string.notification_room_replied), done.says(Notification.EXTRA_TITLE))
        assertEquals("who spoke", "Rex", done.says(Notification.EXTRA_SUB_TEXT))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    @Config(shadows = [RefusingShade::class])
    fun `a progress notice the phone refuses does not end the turn`() {
        RefusingShade.refusesProgress = true
        val rig = newRig(progress = true)
        rig.provider.script(MODEL_ID, reply("The ferry leaves at nine."))
        val id = rig.newChat()

        rig.send(id, "When does the ferry leave?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("one was tried", RefusingShade.refused.get() > 0)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("The ferry leaves at nine.", saved.toText())
        assertNull(saved.stopReason)
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertEquals("the other notices still work", "The ferry leaves at nine.", rig.notice().says(Notification.EXTRA_TEXT))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private fun ChatEngineRig.openRoom(id: Uuid, members: List<Uuid>) = drive {
        service.updateConversationState(id) { c ->
            c.copy(
                title = "Weekend",
                roomMode = RoomMode.OPEN_FLOOR,
                roomHostId = c.assistantId,
                participants = members,
                roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
            )
        }
        service.persistLiveState(id)
    }
}

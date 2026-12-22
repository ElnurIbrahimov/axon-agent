package me.rerere.rikkahub.service.chat

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * B9 (E3): the notification controller sees the engine only through [NotificationHost], so its
 * behaviour is tested on its own: the lock-screen redaction (it was a read-the-source pin in
 * PrivacyPackTest) and the live-update clock it now keeps (it lived in ChatService).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatNotificationSeamTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    private class Host(
        override val context: Context,
        private val hide: Boolean,
        private val chat: Conversation,
    ) : NotificationHost {
        override fun conversation(conversationId: Uuid): Conversation = chat
        override fun hidesContentOnLockScreen(): Boolean = hide
    }

    private fun chat(reply: String): Conversation =
        Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(UIMessage.assistant(reply))))

    private fun posted(): Notification =
        shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()

    @Before
    fun grant() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @Test
    fun `the reply notice keeps its words off the lock screen when he asked`() {
        val chat = chat("the plan for Friday")
        ChatNotificationController(Host(app, hide = true, chat)).sendGenerationDoneNotification(chat.id, "Rex")
        val lockScreen = posted().publicVersion
        assertEquals(app.getString(R.string.app_name), lockScreen.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            app.getString(R.string.notification_locked_hidden),
            lockScreen.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    private fun askFor(command: String): Notification {
        val chat = chat("working on it")
        val input = kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }
        ChatNotificationController(Host(app, hide = false, chat)).sendToolApprovalRequiredNotification(
            chat.id,
            "Rex",
            me.rerere.ai.ui.UIMessagePart.Tool(toolCallId = "c1", toolName = "workspace_shell", input = input.toString()),
        )
        return posted()
    }

    @Test
    fun `a long workspace command sends him to the app instead of showing its harmless start`() {
        val notice = askFor("cd /workspace && ls && " + "echo part; ".repeat(30) + "rm -rf site")
        assertEquals(
            "A 1-line workspace command needs approval. Open Axon to read it.",
            notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertEquals("no Approve on what it cannot show", 0, notice.actions?.size ?: 0)
    }

    @Test
    fun `a short workspace command is shown whole and may be answered from the notice`() {
        val notice = askFor("ls -la")
        assertTrue(notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString().endsWith(": ls -la"))
        assertEquals(2, notice.actions?.size ?: 0)
    }

    @Test
    fun `with the setting off the notice has no lock-screen copy`() {
        val chat = chat("the plan for Friday")
        ChatNotificationController(Host(app, hide = false, chat)).sendGenerationDoneNotification(chat.id, "Rex")
        assertNull(posted().publicVersion)
    }

    /** What a locked phone shows of [posted]: the app's name and "hidden", never the reply. */
    private fun assertHiddenOnLockScreen(posted: Notification) {
        val lockScreen = posted.publicVersion
        assertEquals(app.getString(R.string.app_name), lockScreen.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            app.getString(R.string.notification_locked_hidden),
            lockScreen.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
    }

    @Test
    fun `the live update keeps the reply off the lock screen when he asked`() {
        val chat = chat("the plan for Friday")
        ChatNotificationController(Host(app, hide = true, chat))
            .sendLiveUpdateNotification(chat.id, chat.currentMessages, "Rex")
        assertHiddenOnLockScreen(posted())
    }

    @Test
    fun `the room's live update keeps the room off the lock screen when he asked`() {
        val rex = Uuid.random()
        val chat = chat("the plan for Friday").copy(title = "Friday plans")
        ChatNotificationController(Host(app, hide = true, chat)).sendRoomLiveUpdateNotification(
            conversationId = chat.id,
            presence = me.rerere.rikkahub.room.RoomPresence(),
            roster = listOf(rex),
            names = mapOf(rex to "Rex"),
            current = rex,
        )
        assertHiddenOnLockScreen(posted())
    }

    @Test
    fun `a live update is posted at most once per interval, and the clock goes with the session`() {
        val chat = chat("writing")
        val controller = ChatNotificationController(Host(app, hide = false, chat))
        val start = 10_000L
        assertTrue(controller.liveUpdateDue(chat.id, nowMs = start))
        assertFalse(controller.liveUpdateDue(chat.id, nowMs = start + LIVE_UPDATE_MIN_INTERVAL_MS - 1))
        assertTrue(controller.liveUpdateDue(chat.id, nowMs = start + LIVE_UPDATE_MIN_INTERVAL_MS))
        assertTrue("another chat has its own clock", controller.liveUpdateDue(Uuid.random(), nowMs = start + LIVE_UPDATE_MIN_INTERVAL_MS))
        // The session's teardown drops it: the next update of that chat is not held back.
        controller.dropConversationSequence(chat.id)
        assertTrue(controller.liveUpdateDue(chat.id, nowMs = start + LIVE_UPDATE_MIN_INTERVAL_MS + 1))
    }
}

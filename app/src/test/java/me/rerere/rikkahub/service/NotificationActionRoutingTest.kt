package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automation failure chip's Retry and Pause, the commitment nudge's Done and Snooze and the video
 * notice's Check again carry no conversation id. The first four used to stop at the receiver's
 * conversation check and do nothing.
 */
class NotificationActionRoutingTest {

    @Test
    fun `buttons without a conversation are routed before the conversation check`() {
        listOf(
            ChatNotificationActionReceiver.ACTION_CRON_RETRY,
            ChatNotificationActionReceiver.ACTION_CRON_PAUSE,
            ChatNotificationActionReceiver.ACTION_COMMITMENT_DONE,
            ChatNotificationActionReceiver.ACTION_COMMITMENT_SNOOZE,
            ChatNotificationActionReceiver.ACTION_VIDEO_CHECK_AGAIN,
        ).forEach { assertFalse(it, actionNeedsConversation(it)) }
    }

    @Test
    fun `chat buttons still need their conversation`() {
        listOf(
            ChatNotificationActionReceiver.ACTION_CHAT_REPLY,
            ChatNotificationActionReceiver.ACTION_CHAT_STOP,
            ChatNotificationActionReceiver.ACTION_TOOL_APPROVE,
            ChatNotificationActionReceiver.ACTION_TOOL_DENY,
        ).forEach { assertTrue(it, actionNeedsConversation(it)) }
    }
}

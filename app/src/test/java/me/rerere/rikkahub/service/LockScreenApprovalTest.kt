package me.rerere.rikkahub.service

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Approve tapped on a locked phone did nothing and said nothing: the scheduled job then expired a
 * day later while he believed he had approved it, and the cron Deny was refused locked too. Every
 * Approve now asks for the unlock first (Android 12+). Android sends it as the unlock succeeds, a
 * moment before the keyguard is gone, so the receiver waits that out instead of refusing a real
 * unlock; an Approve that stays locked is answered with a notice, and Deny goes through locked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockScreenApprovalTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        // The resumed run's stand-in worker stays parked: cancel it before the work database
        // closes, or it fails whichever coroutine test runs next.
        rig?.let { TestWorkManager.shutdown(it.app) }
        rig?.close()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val keyguard get() = shadowOf(app.getSystemService(KeyguardManager::class.java))

    private fun lockPhone(locked: Boolean = true) {
        keyguard.setKeyguardLocked(locked)
        keyguard.setIsDeviceLocked(locked)
    }

    private fun Notification.action(title: String): Notification.Action = actions.single { it.title.toString() == title }

    private fun unlockNotice(): Notification? = notifications.getNotification(UNLOCK_TO_APPROVE_NOTIFICATION_ID)

    /** Delivers [intent] to [receiver] as Android does (goAsync works), on the main looper. */
    private fun tap(receiver: BroadcastReceiver, intent: Intent) {
        app.registerReceiver(receiver, IntentFilter(intent.action), Context.RECEIVER_NOT_EXPORTED)
        app.sendBroadcast(intent.setPackage(app.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { what }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun parkedApproval(rig: ChatEngineRig, id: String): CronApprovalDao {
        val approvals = rig.koin.get<CronApprovalDao>()
        rig.drive {
            approvals.insert(
                CronApprovalEntity(
                    id = id, jobId = "job-$id", conversationId = Uuid.random().toString(), toolName = "eval_javascript",
                    argsJson = "{}", createdAtMs = System.currentTimeMillis(), status = "parked",
                ),
            )
        }
        postCronApprovalNotification(rig.app, approvalId = id, jobName = "Daily brief", toolName = "eval_javascript", argsJson = "{}")
        return approvals
    }

    @Test
    fun `the wait for the unlock ends when the keyguard goes, and gives up when it stays`() = runBlocking {
        var lockedFor = 3
        assertTrue(awaitUnlocked(graceMs = 1_000, stepMs = 10) { lockedFor-- > 0 })
        assertFalse(awaitUnlocked(graceMs = 200, stepMs = 10) { true })
    }

    @Test
    fun `a scheduled job's Approve asks for the unlock first, its Deny does not`() {
        postCronApprovalNotification(app, approvalId = "a1", jobName = "Daily brief", toolName = "eval_javascript", argsJson = """{"code":"1+1"}""")

        val posted = notifications.getNotification("a1".hashCode())
        assertTrue(posted.action("Approve").isAuthenticationRequired)
        assertFalse(posted.action("Deny").isAuthenticationRequired)
    }

    @Test
    fun `a chat tool's Approve asks for the unlock first, its Deny does not`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat()
        // A tool the shade may decide (a fetch needs the full card in the app).
        val tool = UIMessagePart.Tool(toolCallId = "c1", toolName = "send_note", input = "{}")
        assertTrue(me.rerere.rikkahub.service.chat.shadeOffersToolDecision(tool.toolName, tool.input))

        rig.service.notifications.sendToolApprovalRequiredNotification(id, "Axon", tool)

        val posted = notifications.allNotifications.single { it.actions?.size == 2 }
        assertTrue(posted.action(app.getString(R.string.notif_action_approve)).isAuthenticationRequired)
        assertFalse(posted.action(app.getString(R.string.notif_action_deny)).isAuthenticationRequired)
    }

    @Test
    fun `a chat tool's Approve that stays locked is answered with an unlock notice`() {
        lockPhone()

        tap(
            ChatNotificationActionReceiver(),
            Intent(ChatNotificationActionReceiver.ACTION_TOOL_APPROVE)
                .putExtra(ChatNotificationActionReceiver.EXTRA_CONVERSATION_ID, Uuid.random().toString())
                .putExtra(ChatNotificationActionReceiver.EXTRA_TOOL_CALL_ID, "c1"),
        )

        waitFor("a locked Approve is not dropped silently") { unlockNotice() != null }
        assertEquals(app.getString(R.string.approval_unlock_title), unlockNotice()!!.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun `a chat tool's Approve sent as the unlock succeeds goes through once the keyguard is gone`() {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = ChatEngineRig(listOf(tool)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } }
        lockPhone()

        tap(
            ChatNotificationActionReceiver(),
            Intent(ChatNotificationActionReceiver.ACTION_TOOL_APPROVE)
                .putExtra(ChatNotificationActionReceiver.EXTRA_CONVERSATION_ID, id.toString())
                .putExtra(ChatNotificationActionReceiver.EXTRA_TOOL_CALL_ID, "call-1")
                .putExtra(ChatNotificationActionReceiver.EXTRA_TOOL_NAME, "send_note"),
        )
        // The keyguard goes half a second after the tap arrived.
        rig.drive { delay(500) }
        lockPhone(locked = false)

        // The tool ran: the approval went through.
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.toolCallId == "call-1" && it.output.isNotEmpty() }
        }
        assertNull("no unlock notice for a real unlock", unlockNotice())
    }

    @Test
    fun `a scheduled job's Approve that stays locked is answered and its card stays for after the unlock`() {
        postCronApprovalNotification(app, approvalId = "a2", jobName = "Daily brief", toolName = "eval_javascript", argsJson = """{"code":"1+1"}""")
        lockPhone()

        tap(CronApprovalReceiver(), Intent(CronApprovalReceiver.ACTION_APPROVE).putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, "a2"))

        waitFor("a locked Approve is not dropped silently") { unlockNotice() != null }
        assertNotNull(notifications.getNotification("a2".hashCode()))
    }

    @Test
    fun `a scheduled job's Approve sent as the unlock succeeds goes through once the keyguard is gone`() {
        val rig = ChatEngineRig().also { rig = it }
        val approvals = parkedApproval(rig, "a4")
        lockPhone()

        tap(CronApprovalReceiver(), Intent(CronApprovalReceiver.ACTION_APPROVE).putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, "a4"))
        // The keyguard goes half a second after the tap arrived.
        rig.drive { delay(500) }
        lockPhone(locked = false)

        rig.awaitValue(what = { "the Approve never landed" }) { rig.drive { approvals.getById("a4") }?.takeIf { it.status == "approved" } }
        rig.awaitValue(what = { "the run never resumed" }) {
            TestWorkManager.started.firstOrNull { it.getString(CronJobWorker.KEY_APPROVAL_RESUME) == "a4" }
        }
        assertNull("no unlock notice for a real unlock", unlockNotice())
        assertNull("the card is gone", notifications.getNotification("a4".hashCode()))
    }

    @Test
    fun `a locked Deny on a scheduled job goes through`() {
        val rig = ChatEngineRig().also { rig = it }
        val approvals = parkedApproval(rig, "a3")
        lockPhone()

        tap(CronApprovalReceiver(), Intent(CronApprovalReceiver.ACTION_DENY).putExtra(CronApprovalReceiver.EXTRA_APPROVAL_ID, "a3"))

        rig.awaitValue(what = { "the Deny never landed" }) { rig.drive { approvals.getById("a3") }?.takeIf { it.status == "denied" } }
        assertNull("the card is gone", notifications.getNotification("a3".hashCode()))
        assertNull("Deny needs no unlock", unlockNotice())
    }
}

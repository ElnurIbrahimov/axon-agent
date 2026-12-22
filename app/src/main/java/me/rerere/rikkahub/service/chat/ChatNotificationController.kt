package me.rerere.rikkahub.service.chat

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import androidx.core.app.NotificationCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.room.RoomNowBar
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.service.ChatNotificationActionReceiver
import me.rerere.rikkahub.service.liveUpdateSegmentColors
import me.rerere.rikkahub.service.liveUpdateStageIndex
import me.rerere.rikkahub.utils.NotificationProgressSpec
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification

/**
 * I8.1 - chat notification production extracted from ChatService (completion / approval /
 * live-update notices, per-conversation id sequences, conversation deep link). It sees the
 * engine only through [NotificationHost] (B9), and keeps its own state (the id sequences and
 * the live-update clock).
 */
/**
 * Fixed id for the per-conversation live-update notification; the stable
 * identity rides a per-conversation tag (see [liveUpdateTag]).
 */
private const val LIVE_UPDATE_NOTIFICATION_ID = 10_000

/** The shortest gap between two live updates of one chat (see liveUpdateDue). */
internal const val LIVE_UPDATE_MIN_INTERVAL_MS = 750L

/**
 * Skill tests and skill drafts run in throwaway chats that are deleted when the run ends. A reply,
 * approval or progress notice for one opened a chat that no longer existed (an empty New Chat), so
 * they post none; the run reports on its own page.
 */
internal fun postsChatNotifications(conversation: me.rerere.rikkahub.data.model.Conversation): Boolean =
    me.rerere.rikkahub.service.AppOrigin.SCRATCH_TITLE_PREFIXES.none { conversation.title.startsWith(it) }

/**
 * Whether the approval notice may carry Approve/Deny. Tools that may never be always-allowed need
 * the in-app card; a Termux or workspace command may be answered from the shade only when it is one
 * short plain line, shown whole in the notice.
 */
internal fun shadeOffersToolDecision(toolName: String, input: String): Boolean =
    toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW &&
        me.rerere.rikkahub.data.ai.tools.ShellApprovalText.approvableOutsideApp(toolName, input)

internal class ChatNotificationController(private val host: NotificationHost) {

    /**
     * Per-conversation notification id / PendingIntent request-code allocator.
     *
     * conversationId.hashCode() (the previous scheme) can collide across different
     * conversationIds, which would let one conversation's live-update notification refresh
     * clobber another's, or let a stale PendingIntent's FLAG_UPDATE_CURRENT silently repoint
     * at the wrong conversation. This registry hands out a distinct, stable sequence number
     * per conversationId instead: stable so repeated calls keep landing on the same
     * notification/PendingIntent (update-in-place, no stacking), collision-free since two
     * different conversationIds can never share a slot.
     */
    private val conversationNotificationSequence = ConcurrentHashMap<Uuid, Int>()
    private val nextConversationNotificationSequence = AtomicInteger(0)

    private fun notificationSequenceFor(conversationId: Uuid): Int =
        conversationNotificationSequence.computeIfAbsent(conversationId) {
            nextConversationNotificationSequence.incrementAndGet()
        }

    /** Perf: when each chat's live update was last posted (per-chunk posting was 20-100/s). */
    private val lastLiveUpdateAtMs = ConcurrentHashMap<Uuid, Long>()

    /**
     * Whether a live update for [conversationId] may be posted at [nowMs]: at most one per
     * [LIVE_UPDATE_MIN_INTERVAL_MS] (~1.3/s keeps it live and cheap; Android dropped most of the
     * rest). A true answer books the post.
     */
    internal fun liveUpdateDue(conversationId: Uuid, nowMs: Long = System.currentTimeMillis()): Boolean {
        val lastPosted = lastLiveUpdateAtMs[conversationId] ?: 0L
        if (nowMs - lastPosted < LIVE_UPDATE_MIN_INTERVAL_MS) return false
        lastLiveUpdateAtMs[conversationId] = nowMs
        return true
    }

    /**
     * Drop the per-conversation sequence (and the live-update clock) when its session is torn
     * down. Ids are allocated monotonically and never reused, so eviction only bounds the map
     * (a later re-notify of the same conversation gets a fresh id, never a recycled one).
     */
    internal fun dropConversationSequence(conversationId: Uuid) {
        conversationNotificationSequence.remove(conversationId)
        lastLiveUpdateAtMs.remove(conversationId)
    }

    // ---- 通知 ----

    internal fun sendGenerationDoneNotification(conversationId: Uuid, senderName: String) {
        // 先取消 Live Update 通知
        cancelLiveUpdateNotification(conversationId)
        // The widget's status line follows the turn's end.
        runCatching { me.rerere.rikkahub.widget.QuickAskWidgetProvider.notifyStateChanged(host.context) }

        val conversation = host.conversation(conversationId)
        if (!postsChatNotifications(conversation)) return
        // Rooms: the round's end reads "Room replied", with who spoke under it.
        val room = conversation.roomMode.isRoom
        host.context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = getGenerationDoneNotificationId(conversationId)
        ) {
            title = if (room) host.context.getString(R.string.notification_room_replied) else senderName
            if (room && senderName.isNotBlank()) subText = senderName
            // Incognito conversations never leak a snippet into the shade.
            content = if (conversation.isEphemeral || me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversation.id.toString())) {
                host.context.getString(R.string.notification_ephemeral_ready)
            } else {
                conversation.currentMessages.lastOrNull()?.toText()
                    ?.let { me.rerere.rikkahub.ui.components.message.cleanSpokenText(it) }
                    ?.take(50)?.trim() ?: ""
            }
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(host.context, conversationId)
            // Answer without opening the app.
            actions = listOf(chatReplyAction(conversationId))
            // No snippet on the lock screen when the pref says so.
            if (host.hidesContentOnLockScreen()) {
                publicTitle = host.context.getString(R.string.app_name)
                publicContent = host.context.getString(R.string.notification_locked_hidden)
            }
        }
    }

    /** Inline reply straight from the completion notice. */
    private fun chatReplyAction(conversationId: Uuid): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(ChatNotificationActionReceiver.KEY_REPLY_TEXT)
            .setLabel(host.context.getString(R.string.chat_notification_reply))
            .build()
        val intent = Intent(host.context, ChatNotificationActionReceiver::class.java).apply {
            action = ChatNotificationActionReceiver.ACTION_CHAT_REPLY
            putExtra(ChatNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            // The receiver's cancel branch existed but no chat sender ever
            // stamped this extra, so replying from the shade left the answered message's
            // completion chip behind (an earlier fix did this for cron only).
            putExtra(
                ChatNotificationActionReceiver.EXTRA_NOTIFICATION_ID,
                getGenerationDoneNotificationId(conversationId),
            )
        }
        val pending = PendingIntent.getBroadcast(
            host.context,
            // +2_000_000 keeps the action's request-code space clear of the deep-link
            // space (+1_000_000) and every other id family.
            notificationSequenceFor(conversationId) + 2_000_000,
            intent,
            // FLAG_MUTABLE is REQUIRED: the system must attach the typed reply text.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return NotificationCompat.Action.Builder(
            0,
            host.context.getString(R.string.chat_notification_reply),
            pending,
        )
            .addRemoteInput(remoteInput)
            .build()
    }

    /** Stop the running generation from the live-update notice. */
    private fun chatStopAction(conversationId: Uuid): NotificationCompat.Action {
        val intent = Intent(host.context, ChatNotificationActionReceiver::class.java).apply {
            action = ChatNotificationActionReceiver.ACTION_CHAT_STOP
            putExtra(ChatNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
        }
        val pending = PendingIntent.getBroadcast(
            host.context,
            notificationSequenceFor(conversationId) + 3_000_000,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Action.Builder(
            0,
            host.context.getString(R.string.stop),
            pending,
        ).build()
    }

    internal fun sendToolApprovalRequiredNotification(
        conversationId: Uuid,
        senderName: String,
        pendingTool: UIMessagePart.Tool,
    ) {
        if (!postsChatNotifications(host.conversation(conversationId))) return
        val toolName = pendingTool.toolName
            .removePrefix("mcp__")
            .substringAfter("__", missingDelimiterValue = pendingTool.toolName.removePrefix("mcp__"))
        // A shell call shows what it will run. Only a single short plain line may be approved
        // from the shade; anything longer, multi-line or with hidden characters opens the app.
        val shade = me.rerere.rikkahub.data.ai.tools.ShellApprovalText.shade(pendingTool.toolName, pendingTool.input)
        val needsApproval = host.context.getString(R.string.setting_mcp_page_needs_approval)
        // U2 - the notice asks in the card's own words, with the picture of the spot when there is one.
        val sentence = me.rerere.rikkahub.service.approvalSentenceFor(host.context, pendingTool)
        val picture = me.rerere.rikkahub.service.ApprovalCrops.fileFor(host.context, pendingTool.toolCallId)
            ?.let { file ->
                runCatching { android.graphics.BitmapFactory.decodeFile(file.path) }
                    .onFailure { android.util.Log.w("ChatNotifications", "approval picture unreadable", it) }
                    .getOrNull()
            }
        host.context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = getToolApprovalNotificationId(conversationId),
        ) {
            title = senderName
            if (shade == null) bigPicture = picture
            content = when {
                shade == null -> "$needsApproval: ${sentence.text}"
                shade.approveInShade -> "$needsApproval: ${shade.text}"
                else -> host.context.resources.getQuantityString(
                    if (pendingTool.toolName in me.rerere.rikkahub.data.ai.tools.ShellRisk.WORKSPACE_SHELLS) {
                        R.plurals.workspace_approval_open_app
                    } else {
                        R.plurals.termux_approval_open_app
                    },
                    shade.lineCount.coerceAtLeast(1),
                    shade.lineCount.coerceAtLeast(1),
                )
            }
            if (shade != null) useBigTextStyle = true
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(host.context, conversationId)
            // approve/deny straight from the shade, once-only. Tools that
            // may never be always-allowed keep their weight: they need the in-app surface.
            if (shadeOffersToolDecision(pendingTool.toolName, pendingTool.input)) {
                actions = listOf(
                    toolDecisionAction(conversationId, pendingTool.toolCallId, toolName, approved = true),
                    toolDecisionAction(conversationId, pendingTool.toolCallId, toolName, approved = false),
                )
            }
        }
    }

    /** approve/deny action for the tool-approval notice (scope: once). */
    private fun toolDecisionAction(
        conversationId: Uuid,
        toolCallId: String,
        toolName: String,
        approved: Boolean,
    ): NotificationCompat.Action {
        val intent = Intent(host.context, ChatNotificationActionReceiver::class.java).apply {
            action = if (approved) {
                ChatNotificationActionReceiver.ACTION_TOOL_APPROVE
            } else {
                ChatNotificationActionReceiver.ACTION_TOOL_DENY
            }
            putExtra(ChatNotificationActionReceiver.EXTRA_CONVERSATION_ID, conversationId.toString())
            putExtra(ChatNotificationActionReceiver.EXTRA_TOOL_CALL_ID, toolCallId)
            putExtra(ChatNotificationActionReceiver.EXTRA_TOOL_NAME, toolName)
        }
        val pending = PendingIntent.getBroadcast(
            host.context,
            // +4M / +5M keep the decision actions clear of every other request-code space.
            notificationSequenceFor(conversationId) + if (approved) 4_000_000 else 5_000_000,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Android 12+ asks for the unlock before it delivers a lock-screen Approve; Deny needs none.
        return NotificationCompat.Action.Builder(
            0,
            host.context.getString(
                if (approved) R.string.notif_action_approve else R.string.notif_action_deny,
            ),
            pending,
        ).setAuthenticationRequired(approved).build()
    }

    /**
     * completion/approval notices used the fixed id 1 for EVERY
     * conversation, so a later turn silently replaced an earlier conversation's notice;
     * they now use the same per-conversation sequence as live updates (+20000, shared
     * between the two so a completion replaces its own conversation's approval prompt).
     */
    private fun getGenerationDoneNotificationId(conversationId: Uuid): Int =
        notificationSequenceFor(conversationId) + 20000

    private fun getToolApprovalNotificationId(conversationId: Uuid): Int =
        notificationSequenceFor(conversationId) + 20000

    /**
     * Live updates post under a stable (tag, id) pair so a notification
     * stranded by a process kill stays addressable: the old id rode the per-process
     * sequence, a restarted process handed the same conversation a different number, and
     * the ongoing, un-swipeable notification could never be cancelled again. The tag
     * carries the conversation identity; the id is fixed and tag-scoped.
     */
    private fun liveUpdateTag(conversationId: Uuid): String = "live-update-$conversationId"

    internal fun sendLiveUpdateNotification(
        conversationId: Uuid,
        messages: List<UIMessage>,
        senderName: String
    ) {
        val lastMessage = messages.lastOrNull() ?: return
        val parts = lastMessage.parts
        val conversation = host.conversation(conversationId)
        if (!postsChatNotifications(conversation)) return

        // The live-update notice carries up to 200 chars of reply/reasoning
        // WHILE the phone sits locked, and had neither the incognito guard nor the
        // lock-screen redaction its completion sibling has. Incognito turns show generic
        // stage text only; the public version is set below in both cases.
        // A locked chat shows no words in the shade either.
        val isEphemeral = conversation.isEphemeral || me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversation.id.toString())
        val (chipText, statusText, contentText) = if (isEphemeral) {
            Triple(
                host.context.getString(R.string.notification_live_update_chip_writing),
                host.context.getString(R.string.notification_ephemeral_ready),
                "",
            )
        } else {
            // 确定当前状态
            determineNotificationContent(parts)
        }

        // Live Updates round - stage segments for the progress style (thinking -> tool ->
        // writing); the chip text above already tracks the same stage for the status bar.
        val stage = liveUpdateStageIndex(parts)

        host.context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = LIVE_UPDATE_NOTIFICATION_ID,
            tag = liveUpdateTag(conversationId)
        ) {
            title = senderName
            content = contentText
            subText = statusText
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useBigTextStyle = true
            contentIntent = getPendingIntent(host.context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
            progress = NotificationProgressSpec(percent = null, segmentColors = liveUpdateSegmentColors(stage))
            // One-tap stop while the turn runs.
            actions = listOf(chatStopAction(conversationId))
            // Lock-screen redaction: incognito always; the pref otherwise.
            if (isEphemeral) {
                publicTitle = host.context.getString(R.string.app_name)
                publicContent = host.context.getString(R.string.notification_ephemeral_ready)
            } else if (host.hidesContentOnLockScreen()) {
                publicTitle = host.context.getString(R.string.app_name)
                publicContent = host.context.getString(R.string.notification_locked_hidden)
            }
        }
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()

        return when {
            // 正在执行工具
            lastTool != null && !lastTool.isExecuted -> {
                // MCP tools are exposed as `mcp__<serverSlug>_<serverName>__<toolName>`; strip
                // both the prefix and the server segment so the notification shows the bare tool
                // name. Non-MCP tool names (no `mcp__` prefix) fall through unchanged via the
                // missingDelimiterValue, instead of being truncated at an embedded `__`.
                val toolName = lastTool.toolName
                    .removePrefix("mcp__")
                    .substringAfter("__", missingDelimiterValue = lastTool.toolName.removePrefix("mcp__"))
                // Never mirror raw tool input into a notification (it can carry
                // message text, file paths or args): the label above names the tool; the body
                // stays empty.
                Triple(
                    host.context.getString(R.string.notification_live_update_chip_tool),
                    host.context.getString(R.string.notification_live_update_tool, toolName),
                    ""
                )
            }
            // 正在思考（Reasoning 未结束）
            lastReasoning != null && lastReasoning.finishedAt == null -> {
                Triple(
                    host.context.getString(R.string.notification_live_update_chip_thinking),
                    host.context.getString(R.string.notification_live_update_thinking),
                    lastReasoning.reasoning.takeLast(200)
                )
            }
            // 正在写回复
            lastText != null -> {
                Triple(
                    host.context.getString(R.string.notification_live_update_chip_writing),
                    host.context.getString(R.string.notification_live_update_writing),
                    lastText.text.takeLast(200)
                )
            }
            // 默认状态
            else -> {
                Triple(
                    host.context.getString(R.string.notification_live_update_chip_writing),
                    host.context.getString(R.string.notification_live_update_title),
                    ""
                )
            }
        }
    }

    /**
     * Rooms on the Now Bar: ONE live update for the whole room, drawn from presence ("Rex, Juno
     * answering", with Stop). Every member's stream posts it under the conversation's tag, so it
     * updates in place; the round's end cancels it and posts "Room replied".
     */
    internal fun sendRoomLiveUpdateNotification(
        conversationId: Uuid,
        presence: RoomPresence,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        current: Uuid?,
    ) {
        val conversation = host.conversation(conversationId)
        if (!postsChatNotifications(conversation)) return
        val isEphemeral = conversation.isEphemeral || me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversation.id.toString())
        val answering = RoomNowBar.answering(presence, roster, current)
        val who = RoomNowBar.names(answering, names)
            .ifBlank { conversation.title.ifBlank { host.context.getString(R.string.app_name) } }
        val stage = RoomNowBar.stage(presence, answering)
        val (chipText, statusText) = when (stage) {
            RoomNowBar.Stage.THINKING -> Pair(
                host.context.getString(R.string.notification_live_update_chip_thinking),
                host.context.getString(R.string.notification_live_update_thinking),
            )
            RoomNowBar.Stage.TOOL -> {
                // The tool's bare name, never its input (see determineNotificationContent).
                val raw = RoomNowBar.toolName(presence, answering).orEmpty()
                val toolName = raw.removePrefix("mcp__")
                    .substringAfter("__", missingDelimiterValue = raw.removePrefix("mcp__"))
                Pair(
                    host.context.getString(R.string.notification_live_update_chip_tool),
                    host.context.getString(R.string.notification_live_update_tool, toolName),
                )
            }
            RoomNowBar.Stage.WRITING -> Pair(
                host.context.getString(R.string.notification_live_update_chip_writing),
                host.context.getString(R.string.notification_live_update_writing),
            )
        }
        host.context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = LIVE_UPDATE_NOTIFICATION_ID,
            tag = liveUpdateTag(conversationId)
        ) {
            title = host.context.getString(R.string.notification_room_answering, who)
            content = statusText
            if (!isEphemeral && conversation.title.isNotBlank()) subText = conversation.title
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            contentIntent = getPendingIntent(host.context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
            progress = NotificationProgressSpec(percent = null, segmentColors = liveUpdateSegmentColors(stage.ordinal))
            // One-tap stop for the whole round.
            actions = listOf(chatStopAction(conversationId))
            if (isEphemeral) {
                publicTitle = host.context.getString(R.string.app_name)
                publicContent = host.context.getString(R.string.notification_ephemeral_ready)
            } else if (host.hidesContentOnLockScreen()) {
                publicTitle = host.context.getString(R.string.app_name)
                publicContent = host.context.getString(R.string.notification_locked_hidden)
            }
        }
    }

    /**
     * The "needs approval" notice used the per-conversation completion id
     * and was never cancelled, so approving in-app left a stale prompt in the shade.
     */
    internal fun cancelToolApprovalNotification(conversationId: Uuid) {
        host.context.cancelNotification(getToolApprovalNotificationId(conversationId))
    }

    internal fun cancelLiveUpdateNotification(conversationId: Uuid) {
        host.context.cancelNotification(
            LIVE_UPDATE_NOTIFICATION_ID,
            tag = liveUpdateTag(conversationId),
        )
    }

    /**
     * Public alias of the conversation deep link for notification producers (scheduled-job
     * result chips, live updates): tapping opens [conversationId] in the app.
     */
    internal fun conversationPendingIntent(conversationId: Uuid): PendingIntent =
        getPendingIntent(host.context, conversationId)

    private fun getPendingIntent(ctx: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(ctx, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            host.context,
            // +1_000_000 keeps this request-code space clear of NotificationTool.kt's own
            // per-conversation sequence (also small ints starting at 1): both target the same
            // RouteActivity with no action/data/categories set, so those intents are
            // Intent.filterEquals-equal aside from extras, meaning the request code is the only
            // thing that tells two PendingIntents apart. Sharing a small-int range would risk a
            // notification-tool PendingIntent for one conversation overwriting a chat
            // PendingIntent for a different one via FLAG_UPDATE_CURRENT.
            notificationSequenceFor(conversationId) + 1_000_000,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }


    // ---- budget alerts ----

    internal fun announceBudgetAlert(
        conversationId: Uuid,
        snapshot: TokenBudgetTracker.Snapshot,
        hard: Boolean,
    ) {
        val cap = (if (hard) snapshot.hardCap else snapshot.softCap) ?: return
        host.context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            // Widened from a 1 024-slot space (two colliding
            // conversation hashes overwrote each other's alert) and moved to a high base
            // clear of every other id space (FGS 2001/7001/41394, live update 10000+seq,
            // done/approval 20000+seq).
            notificationId = me.rerere.rikkahub.utils.NotificationIds.BUDGET_ALERT_BASE +
                (conversationId.hashCode() and me.rerere.rikkahub.utils.NotificationIds.BUDGET_ALERT_MASK),
        ) {
            title = host.context.getString(
                if (hard) R.string.budget_alert_hard_title else R.string.budget_alert_soft_title
            )
            val mediaCalls = me.rerere.rikkahub.data.ai.media.MediaSpendLedger
                .totalCalls(conversationId.toString())
            content = host.context.getString(
                if (hard) R.string.budget_alert_hard_content else R.string.budget_alert_soft_content,
                snapshot.totals.totalTokens.toString(),
                cap.toString(),
            ) + if (mediaCalls > 0) {
                // The alert names the paid-media side too.
                "\n" + host.context.getString(R.string.budget_alert_media_calls, mediaCalls)
            } else {
                ""
            }
            autoCancel = true
            useDefaults = true
            contentIntent = conversationPendingIntent(conversationId)
        }
    }

}

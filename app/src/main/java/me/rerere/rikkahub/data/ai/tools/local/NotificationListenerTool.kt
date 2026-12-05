package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.notifications.NotificationEntry
import me.rerere.rikkahub.data.notifications.NotificationHistoryStore
import me.rerere.rikkahub.data.notifications.NotificationListenerPreferences
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.RikkaNotificationListenerService

private fun NotificationEntry.toJson(): JsonObject = buildJsonObject {
    put("key", key)
    put("package", packageName)
    put("label", label)
    put("title", title)
    put("text", text)
    if (subText.isNotEmpty()) put("sub_text", subText)
    put("post_time_ms", postTimeMs)
    if (actionTitles.isNotEmpty()) {
        put("action_titles", buildJsonArray { actionTitles.forEach { add(it) } })
    }
}

/**
 * Approval policy: both listing tools (`list_recent_notifications` here,
 * `list_active_notifications` below) sit in the ALWAYS_ASK tier - notification content
 * carries OTPs, private messages, and 2FA prompts, so the read gets the same friction
 * as the mutating notification actions. They are ALSO in UNATTENDED_FORBIDDEN (security
 * round; the earlier parked note is closed): a headless run must never read OTP-bearing
 * content into a context with no live approval channel.
 */
fun listRecentNotificationsTool(
    /** The 3-day history in the database; read first, the in-memory ring only when it is empty. */
    history: NotificationHistoryStore? = null,
): Tool = Tool(
    name = "list_recent_notifications",
    description = """
        Return notifications captured by the in-app listener over the last 3 days (kept on the
        phone, so they survive a restart), ordered oldest -> newest. Use limit (default 50, max
        100), package_name (case-insensitive substring match against package or app label), and
        since_unix_ms (only entries posted after this) to narrow the result. Returns
        {error, recovery} if the listener is not bound and nothing is stored.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Cap on returned entries (default 50, max 100)")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional case-insensitive substring filter against package or label")
                })
                put("since_unix_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Only entries with post_time_ms >= this value")
                })
            }
        )
    },
    execute = { input ->
        val limit = input.jsonObject["limit"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 100) ?: 50
        val pkgTyped = input.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull
        val pkgNeedle = pkgTyped?.lowercase()
        val sinceMs = input.jsonObject["since_unix_ms"]?.jsonPrimitive?.longOrNull ?: 0L

        // Rows inside the 3 days only, so stale ones waiting for the prune don't count.
        val stored = history?.count() ?: 0
        val payload = if (history != null && stored > 0) {
            // The database first: it survives the app being killed or updated.
            val entries = history.recent(sinceMs = sinceMs, needle = pkgTyped, limit = limit)
            buildJsonObject {
                put("notifications", buildJsonArray { entries.forEach { add(it.toJson()) } })
                put("total_in_history", stored)
                if (!NotificationListenerHandle.isBound()) {
                    put("warning", "notification_listener_not_bound")
                    put("recovery", NotificationListenerHandle.notBoundEnvelope()["recovery"]!!)
                }
            }
        } else NotificationListenerHandle.withListener { svc ->
            // The same apps stay hidden as in the history (password/authenticator, left out).
            val all = svc.recent.value.let { ring ->
                history?.visible(ring) ?: ring.filterNot { NotificationHistoryStore.isSensitive(it.packageName) }
            }
            val filtered = all.asSequence()
                .filter { it.postTimeMs >= sinceMs }
                .filter {
                    pkgNeedle == null ||
                        it.packageName.lowercase().contains(pkgNeedle) ||
                        it.label.lowercase().contains(pkgNeedle)
                }
                .toList()
                .takeLast(limit)
            buildJsonObject {
                put("notifications", buildJsonArray { filtered.forEach { add(it.toJson()) } })
                put("total_in_buffer", all.size)
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun listActiveNotificationsTool(): Tool = Tool(
    name = "list_active_notifications",
    description = "Notifications currently in the status bar / shade (vs list_recent_notifications = the 3-day history). Use when you need to act on something the user can see now (dismiss, click action). Filters: limit (default 50, max 100), package_name (case-insensitive substring), since_unix_ms.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Cap on returned entries (default 50, max 100)")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional case-insensitive substring filter against package or label")
                })
                put("since_unix_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Only entries with post_time_ms >= this value")
                })
            }
        )
    },
    execute = { input ->
        val limit = input.jsonObject["limit"]?.jsonPrimitive?.intOrNull?.coerceIn(1, 100) ?: 50
        val pkgNeedle = input.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull?.lowercase()
        val sinceMs = input.jsonObject["since_unix_ms"]?.jsonPrimitive?.longOrNull ?: 0L
        val payload = NotificationListenerHandle.withListener { svc ->
            val all = svc.listActive()
            val filtered = all.asSequence()
                .filter { it.postTimeMs >= sinceMs }
                .filter {
                    pkgNeedle == null ||
                        it.packageName.lowercase().contains(pkgNeedle) ||
                        it.label.lowercase().contains(pkgNeedle)
                }
                .toList()
                .take(limit)
            buildJsonObject {
                put("notifications", buildJsonArray { filtered.forEach { add(it.toJson()) } })
                put("total_active", all.size)
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun dismissNotificationTool(): Tool = Tool(
    name = "dismiss_notification",
    description = """
        Dismiss an active notification by its key (obtained from list_active_notifications or
        list_recent_notifications). Only works on currently active notifications; history
        keys for already-dismissed notifications return {error: not_found}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("notification_key", buildJsonObject {
                    put("type", "string")
                    put("description", "The .key field from a previous notifications list call")
                })
            },
            required = listOf("notification_key")
        )
    },
    execute = { input ->
        val key = input.jsonObject["notification_key"]?.jsonPrimitive?.contentOrNull
        if (key.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "notification_key is required") }.toString()
                )
            )
        }
        val payload = NotificationListenerHandle.withListener { svc ->
            // Report what was OBSERVED after the cancel, not that the call
            // was made. A notification that survives the cancel is dispatched, not dismissed.
            val effect = svc.dismissByKey(key)
            buildJsonObject {
                // A notification that survived the cancel is an OBSERVED
                // contradiction (FAILED), not an unconfirmed dispatch; DISPATCHED now means the
                // cancel was accepted but the shade could not be re-read.
                when (effect) {
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED -> Unit
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.FAILED ->
                        put("reason", "still_present")
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED ->
                        put("reason", "unconfirmed")
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN ->
                        put("reason", "not_found")
                }
            }.withEffect(effect)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun notificationActionClickTool(): Tool = Tool(
    name = "notification_action_click",
    description = """
        Fire one of a notification's action buttons (e.g. Reply, Mark as read). Pass either
        action_index (0-based) or action_title (case-insensitive exact match). If the action
        requires text input (e.g. WhatsApp Reply with RemoteInput), returns
        {error: requires_input} - if the app launcher and screen automation tools are enabled,
        open the app with launch_app and drive the input UI with set_text + click_node;
        otherwise tell the user this notification needs manual input.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("notification_key", buildJsonObject {
                    put("type", "string")
                    put("description", "The .key field from a previous notifications list call")
                })
                put("action_index", buildJsonObject {
                    put("type", "integer")
                    put("description", "Zero-based index of the action; mutually exclusive with action_title")
                })
                put("action_title", buildJsonObject {
                    put("type", "string")
                    put("description", "Case-insensitive title of the action")
                })
            },
            required = listOf("notification_key")
        )
    },
    execute = { input ->
        val key = input.jsonObject["notification_key"]?.jsonPrimitive?.contentOrNull
        val idx = input.jsonObject["action_index"]?.jsonPrimitive?.intOrNull
        val title = input.jsonObject["action_title"]?.jsonPrimitive?.contentOrNull
        if (key.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "notification_key is required") }.toString()
                )
            )
        }
        // F8 - Axon's own notifications carry Approve/Deny for pending tools: the agent never
        // answers its own approvals.
        if (me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.isOwnNotificationKey(key)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard
                        .refusal(me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.Reason.APPROVAL_SHADE)
                        .toString()
                )
            )
        }
        if (idx == null && title.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "either action_index or action_title is required")
                    }.toString()
                )
            )
        }
        val payload = NotificationListenerHandle.withListener { svc ->
            when (val res = svc.triggerAction(key, idx, title)) {
                is RikkaNotificationListenerService.TriggerResult.Success -> buildJsonObject {
                    put("action_used", res.actionTitle)
                // PendingIntent.send() succeeding only means the action was
                // dispatched into the notifying app; the notification (and whatever it launches) is
                // outside our observation. DISPATCHED is the ceiling, as with other external effects.
                }.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED)
                RikkaNotificationListenerService.TriggerResult.NotFound -> buildJsonObject {
                    put("error", "not_found")
                }
                RikkaNotificationListenerService.TriggerResult.NoAction -> buildJsonObject {
                    put("error", "no_action")
                }
                is RikkaNotificationListenerService.TriggerResult.RequiresInput -> buildJsonObject {
                    put("error", "requires_input")
                    put("action_title", res.actionTitle)
                    put("recovery", "This action takes user input (e.g. typing a reply). If the app launcher and screen automation tools are enabled, open the app with launch_app and drive the input UI with set_text + click_node; otherwise tell the user this notification needs manual input.")
                }
                is RikkaNotificationListenerService.TriggerResult.SendFailed -> buildJsonObject {
                    put("error", "send_failed")
                    put("reason", res.reason)
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun notificationReplyTool(): Tool = Tool(
    name = "notification_reply",
    description = """
        Reply to a notification in one call. Fills the notification's direct-reply action
        (RemoteInput) with text and fires it — for any app exposing an inline reply (Messages,
        WhatsApp, Telegram). Pass notification_key (from a notifications list call) and text.
        Success returns {action_used, effect: "dispatched"}: the reply was handed to the app and
        THIS TOOL CANNOT CONFIRM DELIVERY - do not tell the user it was delivered.
        Returns {error: no_action} if the notification has no reply action
        (if the app launcher and screen automation tools are enabled, open the app with
        launch_app and drive the input UI with set_text + click_node; otherwise tell the user
        this notification needs manual input), {error: not_found} if the notification is no
        longer active.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("notification_key", buildJsonObject {
                    put("type", "string")
                    put("description", "The .key field from a previous notifications list call")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The reply text to send")
                })
            },
            required = listOf("notification_key", "text")
        )
    },
    execute = { input ->
        val key = input.jsonObject["notification_key"]?.jsonPrimitive?.contentOrNull
        val text = input.jsonObject["text"]?.jsonPrimitive?.contentOrNull
        if (key.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "notification_key is required") }.toString()
                )
            )
        }
        if (text.isNullOrEmpty()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "text is required") }.toString()
                )
            )
        }
        val payload = NotificationListenerHandle.withListener { svc ->
            when (val res = svc.triggerReplyAction(key, text)) {
                is RikkaNotificationListenerService.TriggerResult.Success -> buildJsonObject {
                    put("action_used", res.actionTitle)
                    // pi.send() is void: the reply was HANDED to the app,
                    // and nothing here can see whether WhatsApp/Telegram accepted or delivered it.
                    // `success: true` (as this used to report) asserted a delivery never observed.
                }.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED)
                RikkaNotificationListenerService.TriggerResult.NotFound -> buildJsonObject {
                    put("error", "not_found")
                    put("recovery", "The notification is no longer in the status bar. Re-list active notifications.")
                }
                RikkaNotificationListenerService.TriggerResult.NoAction -> buildJsonObject {
                    put("error", "no_action")
                    put("recovery", "This notification has no direct-reply action. If the app launcher and screen automation tools are enabled, open the app with launch_app and drive the input UI with set_text + click_node; otherwise tell the user this notification needs manual input.")
                }
                is RikkaNotificationListenerService.TriggerResult.RequiresInput -> buildJsonObject {
                    // triggerReplyAction never returns RequiresInput, but the sealed class
                    // demands exhaustiveness — treat it as a no-action fallback.
                    put("error", "no_action")
                    put("recovery", "If the app launcher and screen automation tools are enabled, open the app with launch_app and drive the input UI with set_text + click_node; otherwise tell the user this notification needs manual input.")
                }
                is RikkaNotificationListenerService.TriggerResult.SendFailed -> buildJsonObject {
                    put("error", "send_failed")
                    put("reason", res.reason)
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun notificationStatusTool(
    listenerPrefs: NotificationListenerPreferences,
    telegramPrefs: TelegramBotPreferences,
): Tool = Tool(
    name = "notification_status",
    parallelSafe = true,
    description = """
        Returns a snapshot of the notification listener subsystem: whether the OS has bound
        the service, ring buffer size, current whitelist size, and whether forwarding has his
        own Telegram chat with the bot to go to (which auto-route forwarding requires).
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val bound = NotificationListenerHandle.isBound()
        val ringSize = RikkaNotificationListenerService.instance?.recent?.value?.size ?: 0
        val cfg = try { listenerPrefs.current() } catch (_: Throwable) { null }
        val tg = try { telegramPrefs.current() } catch (_: Throwable) { null }
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("service_bound", bound)
                    put("ring_buffer_count", ringSize)
                    put("whitelist_count", cfg?.whitelist?.size ?: 0)
                    put("forwards_to_own_telegram_chat", me.rerere.rikkahub.service.notificationForwardTarget(tg) != null)
                }.toString()
            )
        )
    }
)

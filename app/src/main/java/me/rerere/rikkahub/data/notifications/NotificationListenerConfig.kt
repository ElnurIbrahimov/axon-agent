package me.rerere.rikkahub.data.notifications

/**
 * Persisted preferences for the notification listener subsystem.
 *
 * @property whitelist package names whose notifications should be auto-forwarded to the
 *   user's default Telegram chat. Empty by default - nothing is forwarded.
 * @property historyLeftOut package names whose notifications are never kept in the 3-day
 *   history ([NotificationHistoryStore]). Password and authenticator apps never are anyway.
 */
data class NotificationListenerConfig(
    val whitelist: Set<String> = emptySet(),
    val historyLeftOut: Set<String> = emptySet(),
)

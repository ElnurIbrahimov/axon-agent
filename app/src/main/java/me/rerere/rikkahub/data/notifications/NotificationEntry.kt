package me.rerere.rikkahub.data.notifications

/**
 * Snapshot of a Notification at the moment it was posted. The listener service stores
 * these in a 500-entry in-memory ring buffer and, for 3 days, in the database
 * ([NotificationHistoryStore]) so the LLM can query history even after the source
 * notification was dismissed by its owning app or the app restarted.
 */
data class NotificationEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val title: String,
    val text: String,
    val subText: String,
    val postTimeMs: Long,
    val actionTitles: List<String>,
    /** True for foreground-service / persistent notifications (FLAG_ONGOING_EVENT). */
    val ongoing: Boolean = false,
)

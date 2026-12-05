package me.rerere.rikkahub.data.timeline

/**
 * SOTA plan 1.1 - one dated item on the Life Timeline, projected read-only from an
 * existing store (chats, memories, artifacts, research, runs, schedules).
 * No new storage: the timeline is a query-time merge over DAOs.
 */
data class TimelineEvent(
    val id: String,
    val kind: TimelineKind,
    val title: String,
    val snippet: String,
    val timestampMs: Long,
    val target: TimelineTarget,
) {
    companion object {
        internal fun snippetOf(text: String, max: Int = 120): String =
            text.replace('\n', ' ').trim().take(max)
    }
}

enum class TimelineKind { CHAT, MEMORY, ARTIFACT, RESEARCH, RUN, JOB }

/** Where tapping an event lands; the UI maps these to routes. */
sealed interface TimelineTarget {
    data class Chat(val conversationId: String) : TimelineTarget
    data object Memory : TimelineTarget
    data object Artifacts : TimelineTarget
    data object Research : TimelineTarget
    data object AgentRuns : TimelineTarget
    data object ScheduledJobs : TimelineTarget
}

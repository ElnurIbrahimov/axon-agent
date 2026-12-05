package me.rerere.rikkahub.service

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ContextCompactionView

/** How a brief turn reads once cut after its run (see [briefRequestLabel]). */
internal const val BRIEF_LABEL_PREFIX = "(Daily brief for "

/**
 * A Daily brief run's request turn. Turns written before [AppOrigin.DAILY_BRIEF] existed are
 * scheduled-job turns already cut to their dated label, and count too.
 */
internal fun UIMessage.isDailyBriefTurn(): Boolean =
    role == MessageRole.USER && (
        appOrigin == AppOrigin.DAILY_BRIEF ||
            (appOrigin == AppOrigin.SCHEDULED_JOB && toText().startsWith(BRIEF_LABEL_PREFIX))
        )

/**
 * The Daily brief writes every morning into one chat, but each brief is a fresh request: the
 * model sees the messages from the newest brief turn onward, never the earlier days (they cost
 * 175K tokens a run and made each brief read as a continuation of the last). The owner's replies
 * after a brief come after its turn, so they continue from it. A chat without brief turns comes
 * back as the same list.
 *
 * A REQUEST shape only (applied to the wire copy in GenerationLoop), never to stored messages.
 *
 * A compaction summary right before the turn stays: that is where ContextCompactionView puts a
 * request it folded into the summary mid-run, so the summary holds this run's own work.
 */
internal fun List<UIMessage>.fromLastDailyBrief(): List<UIMessage> {
    val start = indexOfLast { it.isDailyBriefTurn() }
    if (start <= 0) return this
    if (start == 1 && first().isCompactionSummary()) return this
    return subList(start, size).toList()
}

private fun UIMessage.isCompactionSummary(): Boolean =
    isSynthetic && role == MessageRole.USER && toText().startsWith(ContextCompactionView.SUMMARY_HEADER)

/**
 * The reply a run delivered. Only what existed when that run finished ([deliveredAtMs]) counts: the
 * brief's chat is shared, so a later try (failed, timed out) or follow-up sits under it too. In the
 * Daily brief's chat it is then the first answer under the newest brief turn; any other chat: its
 * last answer.
 */
internal fun deliveredReply(
    messages: List<UIMessage>,
    deliveredAtMs: Long? = null,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): UIMessage? {
    val then = if (deliveredAtMs == null) {
        messages
    } else {
        messages.filter { it.createdAt.toInstant(zone).toEpochMilliseconds() <= deliveredAtMs }
    }
    val brief = then.indexOfLast { it.isDailyBriefTurn() }
    val underBrief = if (brief < 0) null else then.subList(brief + 1, then.size).firstOrNull { it.role == MessageRole.ASSISTANT }
    return underBrief ?: then.lastOrNull { it.role == MessageRole.ASSISTANT }
}

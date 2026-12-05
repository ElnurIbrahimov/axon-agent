package me.rerere.rikkahub.data.brief

import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

/**
 * The "Research digest" preset. One stable-id LLM job that calls the
 * snippet-only `research_digest` tool on a standing topic and delivers a compact cited
 * digest. Unattended-legal by construction: the tool fetches no pages (search-result
 * snippets only), so scheduled runs never touch an arbitrary URL. Re-creating updates the
 * same row; delivery, notification preview and inline reply all come from the existing
 * scheduled-job machinery.
 */
object ResearchDigestJob {

    /** Stable job id - the preset owns exactly one row. */
    const val JOB_ID = "research-digest"
    const val DEFAULT_HOUR = 9
    const val DEFAULT_MINUTE = 0

    internal fun build(
        assistantId: String,
        hour: Int,
        minute: Int,
        topic: String,
        nowMs: Long,
        name: String,
    ): ScheduledJobEntity = ScheduledJobEntity(
        id = JOB_ID,
        name = name,
        prompt = prompt(topic),
        assistantId = assistantId,
        scheduleType = "cron",
        enabled = true,
        createdAtMs = nowMs,
        mode = "llm",
        cronExpression = "${minute.coerceIn(0, 59)} ${hour.coerceIn(0, 23)} * * *",
        catchup = "skip",
        description = "Standing research topic digest, snippets only (Scheduled jobs page).",
        tags = "digest",
    )

    internal fun prompt(topic: String): String {
        val cleanTopic = topic.replace('"', ' ').replace("\n", " ").trim().take(300)
        return """
            Run the user's research digest for the standing topic: "$cleanTopic".
            Steps:
            1) Call research_digest with question="$cleanTopic".
            2) Reply with a compact digest: 4-8 short bullets of the key findings (each with its [citation] marker when present), then a one-line source list (names only).
            Rules: no preamble, no headings, at most ~12 short lines. If the tool fails or returns nothing useful, say so in one line instead of inventing content. Write in the user's language when it is clear from context, otherwise in English.
        """.trimIndent()
    }
}

package me.rerere.rikkahub

import me.rerere.rikkahub.utils.isSafeConversationId

/**
 * The pure part of the intent routing table.
 *
 * RouteActivity.handleIntent still performs the side effects (navigation stack, toasts,
 * clipboard, screen capture), but deciding *where* a stateless action or a deep-link extra
 * lands is pure and lives here where it can be unit-tested. Previously the decision was
 * buried in a 150-line activity method and every precedence bug was only observable on a
 * device.
 */
internal fun resolveStaticActionScreen(action: String?): Screen? = when (action) {
    ACTION_TRANSLATE -> Screen.Translator
    ACTION_OPEN_RUNS -> Screen.SettingAgentActivity
    // Direct-mode cron runs have no conversation; their failure notification
    // must still land on the job list.
    ACTION_OPEN_SCHEDULED_JOBS -> Screen.SettingScheduledJobs
    ACTION_OPEN_BACKUP -> Screen.Backup
    else -> null
}

/**
 * Deep-link extras, in precedence order (commitments > skills > conversation id).
 * An unsafe/absent conversation id falls through to null instead of throwing in composition
 * (the same safe-id rule the other ingest points use).
 */
internal fun resolveDeepLinkScreen(
    openCommitments: Boolean,
    openSkills: Boolean,
    conversationId: String?,
    openJournal: Boolean = false,
    openResearch: Boolean = false,
    openToday: Boolean = false,
): Screen? = when {
    // Phase 8 - the commitment nudge notification deep-links here.
    openCommitments -> Screen.Commitments
    // The Forge proposal notification deep-links here.
    openSkills -> Screen.Skills
    // Phase 4 - the "calls ready to check" notification deep-links here.
    openJournal -> Screen.Journal
    // Phase 5 - a watched topic changed: its new report is in Research history.
    openResearch -> Screen.SettingResearch
    // The home-screen widget's "Today" pill.
    openToday -> Screen.Today
    else -> conversationId?.takeIf(::isSafeConversationId)?.let { Screen.Chat(it) }
}

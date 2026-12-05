package me.rerere.rikkahub.service

/**
 * The app writes some messages itself to drive a run: a scheduled job's task, a sub-agent's
 * brief, a skill draft or test, an automation's prompt, the Termux "job finished" nudge. They go
 * in as user messages (that is what starts a reply) and showed in the chat as if the user had
 * typed them. Each is now tagged with where it came from (UIMessage.appOrigin); the chat keeps a
 * tagged message out of view and the model still reads it.
 */
object AppOrigin {
    const val SCHEDULED_JOB = "scheduled_job"

    /** A Daily brief run's request turn: the model's context starts at the newest one (see fromLastDailyBrief). */
    const val DAILY_BRIEF = "daily_brief"
    const val SUB_AGENT = "sub_agent"
    const val SKILL_DRAFT = "skill_draft"
    const val SKILL_TEST = "skill_test"
    const val AUTOMATION = "automation"
    const val TERMUX = "termux"

    /** Titles of the throwaway chats skill drafting and skill tests run in (deleted when done). */
    val SCRATCH_TITLE_PREFIXES = listOf("[Forge draft]", "[Skill test]")

    /** Titles of chats the app ran, not the owner: jobs, sub-agents, automations, scratch. */
    val MACHINE_TITLE_PREFIXES = SCRATCH_TITLE_PREFIXES + listOf("[Scheduled] ", "[Sub-agent] ", "[External] ")

    fun isMachineChatTitle(title: String): Boolean = MACHINE_TITLE_PREFIXES.any { title.startsWith(it) }

    /**
     * Titles kept out of the chat drawer's list: the scratch chats, and sub-agent runs (one per
     * delegated task; the Runs page lists and opens them). Scheduled runs stay in the drawer: the
     * owner reads a job's result there.
     */
    val DRAWER_HIDDEN_TITLE_PREFIXES = SCRATCH_TITLE_PREFIXES + "[Sub-agent] "

    fun isHiddenFromDrawer(title: String): Boolean = DRAWER_HIDDEN_TITLE_PREFIXES.any { title.startsWith(it) }
}

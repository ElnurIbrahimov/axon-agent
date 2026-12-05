package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D2-F1 - `edit_job` sat outside both tiers while every sibling job mutator was
 * inside them, so a model could rewrite a job's prompt, actions and cadence (and re-arm it)
 * without an approval prompt or a headless refusal.
 *
 * This pins the whole family, not just edit_job: a new job mutator that forgets one tier
 * fails here.
 */
class JobMutatorApprovalCoverageTest {

    private val jobMutators = listOf(
        "schedule_job",
        "edit_job",
        "delete_job",
        "pause_job",
        "resume_job",
        "trigger_job_now",
    )

    @Test
    fun `every job mutator asks in chat`() {
        jobMutators.forEach { name ->
            assertTrue("$name is missing from ALWAYS_ASK", name in ToolApprovalDefaults.ALWAYS_ASK)
        }
    }

    @Test
    fun `every job mutator is forbidden in an unattended run`() {
        jobMutators.forEach { name ->
            assertTrue(
                "$name is missing from UNATTENDED_FORBIDDEN",
                name in ToolApprovalDefaults.UNATTENDED_FORBIDDEN,
            )
        }
    }
}

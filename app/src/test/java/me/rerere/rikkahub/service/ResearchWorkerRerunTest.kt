package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A rerun of a background research run (WorkManager runs it again after a stop) first looks at
 * its row: a finished run only delivers its report again, a deleted one ends, and only an
 * unfinished one researches. A stop while the report was being posted used to pay the whole deep
 * run again.
 */
class ResearchWorkerRerunTest {

    private fun row(status: String, error: String? = null) = ResearchRunEntity(
        id = "run-1",
        question = "q",
        status = status,
        reportMd = "## Answer",
        error = error,
        createdAt = 1L,
        updatedAt = 2L,
    )

    @Test
    fun `a run whose row is gone ends`() {
        assertEquals(RerunAction.Gone, researchRerunAction(null))
    }

    @Test
    fun `a finished run delivers its saved report instead of researching again`() {
        assertEquals(RerunAction.Deliver, researchRerunAction(row(ResearchRunEntity.STATUS_SUCCEEDED)))
        assertEquals(RerunAction.Deliver, researchRerunAction(row(ResearchRunEntity.STATUS_PARTIAL)))
    }

    @Test
    fun `a deep run that crashed late resumes from its checkpoint a couple of times`() {
        val failed = me.rerere.rikkahub.data.ai.research.ResearchResult.STATUS_FAILED
        assertEquals(true, retryAfterCrash(deep = true, status = failed, error = "IllegalStateException: boom", attempt = 0, hasCheckpoint = true))
        assertEquals(true, retryAfterCrash(deep = true, status = failed, error = null, attempt = 1, hasCheckpoint = true))
        assertEquals("two retries, then it ends", false, retryAfterCrash(deep = true, status = failed, error = "boom", attempt = 2, hasCheckpoint = true))
        assertEquals("a standard run has no checkpoint to resume", false, retryAfterCrash(deep = false, status = failed, error = "boom", attempt = 0, hasCheckpoint = true))
        assertEquals("no checkpoint, nothing to resume", false, retryAfterCrash(deep = true, status = failed, error = "boom", attempt = 0, hasCheckpoint = false))
        assertEquals("no sources has its own retry", false, retryAfterCrash(deep = true, status = failed, error = "no_sources", attempt = 0, hasCheckpoint = true))
        assertEquals(
            "a refused key fails the same way every time",
            false,
            retryAfterCrash(deep = true, status = failed, error = "provider_refused: 402 Insufficient Balance", attempt = 0, hasCheckpoint = true),
        )
        for (status in listOf(
            me.rerere.rikkahub.data.ai.research.ResearchResult.STATUS_SUCCEEDED,
            me.rerere.rikkahub.data.ai.research.ResearchResult.STATUS_PARTIAL,
        )) {
            assertEquals("a run with a report delivers it: $status", false, retryAfterCrash(deep = true, status = status, error = null, attempt = 0, hasCheckpoint = true))
        }
    }

    @Test
    fun `a failed, interrupted or running run researches`() {
        assertEquals(RerunAction.Run, researchRerunAction(row(ResearchRunEntity.STATUS_FAILED, "no_sources")))
        assertEquals(RerunAction.Run, researchRerunAction(row(ResearchRunEntity.STATUS_FAILED, "interrupted")))
        assertEquals(RerunAction.Run, researchRerunAction(row(ResearchRunEntity.STATUS_RUNNING)))
    }
}

package me.rerere.rikkahub.data.ai.research

import kotlinx.serialization.Serializable

/**
 * Where a deep (team) run stood at its last checkpoint: the plan, how far the rounds got, what it
 * already searched and read, and every fact. A run stopped by the system (the network dropped,
 * the phone ended the work) resumes from here instead of starting over; one stopped by the owner
 * does not resume.
 *
 * Written whole at each boundary (after planning, after each round, when searching ends) and
 * once more when the run is stopped. Claims are not kept: a resume rebuilds them.
 */
@Serializable
data class ResearchCheckpoint(
    val format: Int = FORMAT,
    val areas: List<TeamArea>,
    /** Rounds finished (0 = planned only). */
    val roundsDone: Int,
    /** Follow-up rounds finished (the first round not counted). */
    val followUps: Int,
    /** True once the searching ended and only writing was left. */
    val searchDone: Boolean,
    val tried: List<String>,
    val pagesFound: Int,
    val emptySearches: Int,
    val maxReads: Int,
    /** Time the run had used across all its attempts. */
    val spentMs: Long,
    /** Pages read (or tried); their text is cut to what a prompt can use. */
    val sources: List<ResearchSource>,
    val facts: List<ResearchFact>,
    /** Attempts that resumed from a checkpoint so far. */
    val resumes: Int = 0,
) {
    companion object {
        const val FORMAT = 1
    }
}

/** Where a run's checkpoints go (the database in the app, a list in tests). */
fun interface ResearchCheckpointSink {
    suspend fun save(checkpoint: ResearchCheckpoint)
}

/** A resume gets the time the run had left, but never less than its writer and checks need. */
internal fun resumeBudgetMs(checkpoint: ResearchCheckpoint, totalMs: Long): Long =
    maxOf(totalMs - checkpoint.spentMs, RESUME_MIN_BUDGET_MS)

/** The writer, the sentence check and the answer check, plus a little searching. */
internal const val RESUME_MIN_BUDGET_MS = DeepResearchEngine.TEAM_WRITER_RESERVE_MS + 2 * 60 * 1000L

/** A run resumed this many times is finished from its checkpoint instead (no restart loop). */
internal const val MAX_RESEARCH_RESUMES = 4

/** What [DeepResearchEngine.run] hands a team run about checkpoints. */
internal class TeamRunState(
    val checkpoint: ResearchCheckpointSink? = null,
    val resumeFrom: ResearchCheckpoint? = null,
    val spentMs: () -> Long = { 0L },
    /** Receives the team run's "checkpoint now" action, for a stop. */
    val onCheckpointReady: (suspend () -> Unit) -> Unit = {},
)

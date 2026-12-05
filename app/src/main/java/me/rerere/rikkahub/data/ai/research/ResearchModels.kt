package me.rerere.rikkahub.data.ai.research

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** One cited source gathered during a deep-research run. */
@Serializable
data class ResearchSource(
    val id: String,
    val title: String,
    val url: String,
    val domain: String,
    val publishedDate: String? = null,
    /** Extracted text; null when the source was never read. */
    val text: String? = null,
    /** Set when the read failed or timed out — the source stays citable by title only. */
    val readError: String? = null,
    /**
     * How the text was obtained when not by a plain read of [url]: "render" (on-device
     * browser), "open_access" (a free copy of the paper) or "archive" (Internet Archive).
     */
    val readVia: String? = null,
    /** Which sub-question surfaced this source (coverage trail). */
    val forSubQuestion: String? = null,
    /** Research upgrade R3.4 - the quotes the run's facts took from this page (set when the run is saved). */
    val quotes: List<String> = emptyList(),
    /**
     * True when the search that found this page was really restricted to the run's recency
     * window (every engine that answered applies the filter). Not saved: it only decides what
     * the writer is told about the window.
     */
    @Transient val recencyFiltered: Boolean = false,
    /**
     * R6 - the links in the page's article body (address and anchor text, page order). Kept in
     * memory only: a follow-up step may open the few that would settle what is still missing.
     */
    @Transient val links: List<PageLink> = emptyList(),
)

/** R6 - one link found in a read page's article body. */
@Serializable
data class PageLink(val url: String, val text: String)

/**
 * Research upgrade R3.2 - one research run as asked for, wherever it runs: inline in the tool
 * call, or in the background worker (it travels in the work's input data, so it is plain JSON).
 */
@Serializable
data class ResearchRequest(
    val runUid: String,
    val question: String,
    val maxSources: Int,
    val deep: Boolean,
    val conversationId: String? = null,
    /** The asking assistant's chat model, preferred for planning and writing. */
    val preferredModelId: String? = null,
    val startedAt: Long,
    /** A deep run's team size; null takes the default. */
    val workers: Int? = null,
    /** A deep run's time budget; null takes the inline budget. */
    val budgetMs: Long? = null,
    /** How the user wants the answer (format, scope, timeframe), in their words. */
    val instructions: String? = null,
    /** R9 - search only these sites (bare hosts); empty searches the whole web. */
    val sites: List<String> = emptyList(),
    /** R9 - never use these sites (bare hosts), on top of the owner's blocked list. */
    val excludeSites: List<String> = emptyList(),
)

/**
 * Result of [DeepResearchEngine.run]. `status`: succeeded | partial | failed — `partial`
 * means the wall-clock budget ran out and the gathered sources are returned as-is (the
 * caller must not present a partial gathering as a finished report).
 */
@Serializable
data class ResearchResult(
    val status: String,
    val reportMd: String,
    val sources: List<ResearchSource>,
    val error: String? = null,
    /**
     * Honesty round - sub-question searches that returned zero sources (nonexistent topic
     * OR rate-limited/blocked engines - the two are indistinguishable from here, so the
     * report says so instead of silently reading thin).
     */
    val emptySearches: Int = 0,
    /**
     * Optional pipeline stages that were skipped because the time budget could
     * not fit them ("gap", "gap_2", "final_synthesis"). Empty on runs where everything ran.
     */
    val skippedStages: List<String> = emptyList(),
    /** Research upgrade R1.3 - the quoted facts the report was written from (empty on the legacy path). */
    val facts: List<ResearchFact> = emptyList(),
    /** Research upgrade R1.5 - how the cited sentences fared against their quotes (null when not checked). */
    val claims: ClaimStats? = null,
    /** Phase 5 - the key claims with their standing (empty on the legacy path). */
    @kotlinx.serialization.Transient val claimGraph: List<ResearchClaim> = emptyList(),
    /** How the answer held up against the question's conditions (null when not checked). */
    val answerCheck: AnswerCheckStats? = null,
    /** How the report held up against the user's own requirements (null when they gave none). */
    val requirements: RequirementStats? = null,
    /** F1 - pages whose extraction timed out or came back empty, and what the retry recovered. */
    val extraction: ExtractionStats? = null,
) {
    companion object {
        const val STATUS_SUCCEEDED = "succeeded"
        const val STATUS_PARTIAL = "partial"
        const val STATUS_FAILED = "failed"
    }
}

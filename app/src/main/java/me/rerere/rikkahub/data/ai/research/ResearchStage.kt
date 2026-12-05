package me.rerere.rikkahub.data.ai.research

import me.rerere.ai.core.ReasoningLevel

/**
 * Which step of a research run a model call serves, and whether that step gets to think.
 * Planning and writing think (owner's choice after a paired replay on the same 20 questions,
 * 2026-11-21): no thinking 10/20 correct in 28 s, planning only 7/20 in 38 s, planning and writing
 * 13/20 in 126 s, all four thinking steps 11/20 in 172 s. Follow-up queries and the final checks
 * do not; neither do the many small mechanical calls (skimming results, pulling quotes, checking
 * one sentence against one quote): it costs time and reply tokens and once starved the sentence
 * check (its 8k reply was spent reasoning).
 */
enum class ResearchStage(val thinks: Boolean) {
    PLAN(true),
    SCREEN(false),
    EXTRACT(false),
    GAP(false),
    /** R6 - a team worker's own "what is still missing" step: small and many at once, so no thinking. */
    WORKER_STEP(false),
    CLAIM_GRAPH(false),
    CLAIM_CHECK(false),
    ANSWER_CHECK(false),
    REQUIREMENTS(false),
    WRITE(true),
    /** The writer's second try when the thinking one ran out of time: the same prompt, written straight. */
    WRITE_PLAIN(false),
    PAPER(false),
    ;

    val reasoningLevel: ReasoningLevel get() = if (thinks) ReasoningLevel.HIGH else ReasoningLevel.OFF
}

package me.rerere.rikkahub.data.ai.research

/**
 * What a run cut short (budget, cancel, a refused key, process death) shows, best first:
 * the report as last published (checked, or a draft under its "not yet checked" line), else the
 * facts it extracted as a cited digest, else the links it gathered.
 */
internal fun researchPartialReport(
    question: String,
    sources: List<ResearchSource>,
    facts: List<ResearchFact>,
    published: String?,
): String = when {
    published != null -> published
    facts.isNotEmpty() -> factMarkersToCitations(factsDigest(facts), facts, sources)
    else -> linksReport(question, sources)
}

/** The facts with their [Fn] markers, for a run that never reached its writer. */
internal fun factsDigest(facts: List<ResearchFact>): String = buildString {
    appendLine("## Answer")
    appendLine("The research stopped before its report was written. What the sources say:")
    appendLine()
    facts.forEach { appendLine("- ${it.text} [${it.id}]") }
}

internal fun linksReport(question: String, sources: List<ResearchSource>): String = buildString {
    appendLine("## Answer")
    appendLine("The research budget ran out before a report could be written. The sources below were gathered and can be used for a follow-up pass.")
    appendLine()
    appendLine("## Sources gathered")
    sources.forEach { appendLine("- [${it.title}](${it.url}) — ${it.domain}") }
    appendLine()
    appendLine("Question: $question")
}

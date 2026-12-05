package me.rerere.rikkahub.data.ai.memory.belief

import me.rerere.rikkahub.data.ai.memory.MemoryOp

/**
 * Where an extracted fact came from (plan 1.5): his own words by default, accepted advice when
 * the extractor marked "source":"assistant", a tool result for "source":"tool". [base] carries what
 * the caller knows about the whole batch (a compaction summary, the conversation); null reads as
 * his words in [conversationId]. His hedge is the extractor's verbatim copy, else whatever the
 * hedge lexicon finds in the stored text. The extracting model's own confidence is never used.
 */
internal fun extractionProvenance(op: MemoryOp, base: Provenance?, conversationId: String): Provenance? {
    val content: String
    val hedge: String?
    val fromAssistant: Boolean
    val fromTool: Boolean
    when (op) {
        is MemoryOp.Add -> {
            content = op.content
            hedge = op.hedge
            fromAssistant = op.fromAssistant
            fromTool = op.fromTool
        }
        is MemoryOp.Update -> {
            content = op.content
            hedge = op.hedge
            fromAssistant = op.fromAssistant
            fromTool = op.fromTool
        }
        // Journal entries are not memories.
        else -> return null
    }
    val source = when {
        fromTool -> BeliefSource.SEEN
        fromAssistant -> BeliefSource.ADVICE
        else -> base?.source ?: BeliefSource.SAID
    }
    return Provenance(
        source = source,
        hedge = hedge ?: BeliefMath.hedgeOf(content)?.words,
        conversationId = base?.conversationId ?: conversationId,
        viaCompaction = base?.viaCompaction ?: false,
        toolSaid = base?.toolSaid ?: false,
        lang = base?.lang,
    )
}

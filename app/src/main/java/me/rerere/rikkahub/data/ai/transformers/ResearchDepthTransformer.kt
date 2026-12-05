package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage

/**
 * Research upgrade R3.1 - the depth picked in the composer. A message sent with Research or Deep
 * is followed by an instruction to answer it with one deep_research call at that depth; the
 * model still writes the question itself, so "now compare it with X" becomes a full question.
 * Only the latest user message counts: a follow-up to an earlier report is answered normally.
 */
object ResearchDepthTransformer : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> =
        applyResearchDepth(messages)
}

internal fun applyResearchDepth(messages: List<UIMessage>): List<UIMessage> {
    val last = messages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }
    if (last < 0) return messages
    val depth = when (messages[last].researchDepth) {
        "research" -> "standard"
        "deep" -> "deep"
        else -> return messages
    }
    val note = UIMessage.user(
        "<research_depth>The user chose ${if (depth == "deep") "Deep research" else "Research"} for the message " +
            "above. Answer it by calling deep_research once with depth \"$depth\" and the full question, written " +
            "so it stands alone (resolve references to earlier messages). If the user said how they want the answer " +
            "(a table, a length, a timeframe, what to compare), pass that in \"instructions\" in their words. Do not " +
            "search separately first.</research_depth>",
    ).copy(isSynthetic = true)
    return messages.subList(0, last + 1) + note + messages.subList(last + 1, messages.size)
}

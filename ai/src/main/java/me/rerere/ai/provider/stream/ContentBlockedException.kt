package me.rerere.ai.provider.stream

import java.io.IOException

/**
 * The provider stopped generation for the OUTPUT side. Gemini reports this as
 * a candidate `finishReason` of SAFETY / RECITATION / PROHIBITED_CONTENT / BLOCKLIST / SPII
 * with no (usable) content. Deterministic for the same provider: the retry loop must not
 * replay it in place, while cross-provider failover stays available.
 */
class ContentBlockedException(
    val reason: String,
    message: String = "Content blocked: $reason",
) : IOException(message) {

    companion object {
        val BLOCKED_FINISH_REASONS = setOf(
            "SAFETY",
            "RECITATION",
            "PROHIBITED_CONTENT",
            "BLOCKLIST",
            "SPII",
            // Claude: the model's safety classifiers declined the request.
            "refusal",
        )

        /** Typed failure for a block-type finish reason, or null. */
        fun fromFinishReason(reason: String?): ContentBlockedException? =
            reason?.takeIf { it in BLOCKED_FINISH_REASONS }?.let { ContentBlockedException(it) }
    }
}

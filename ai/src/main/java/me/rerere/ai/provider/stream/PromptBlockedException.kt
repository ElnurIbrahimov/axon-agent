package me.rerere.ai.provider.stream

import java.io.IOException

/**
 * The provider refused to generate for the prompt itself. Google reports this
 * as `promptFeedback.blockReason` (SAFETY, BLOCKLIST, ...) on the stream's first event;
 * the request is deterministic, so replaying it only repeats the refusal.
 *
 * The generation retry loop must not retry it in place, but cross-provider failover stays
 * available: a different provider in the chain may well answer the same content.
 */
class PromptBlockedException(
    val reason: String,
    message: String = "Prompt blocked: $reason",
) : IOException(message)

package me.rerere.rikkahub.service

/**
 * SOTA round - effective memory-recall gate for a run: a per-conversation override
 * ("Memory for this chat") wins over the assistant's enableMemory flag (null = inherit).
 */
internal fun resolveMemoryEnabled(overridden: Boolean?, assistantEnabled: Boolean): Boolean =
    overridden ?: assistantEnabled

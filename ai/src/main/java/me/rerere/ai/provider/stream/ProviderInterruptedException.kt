package me.rerere.ai.provider.stream

import java.io.IOException

/**
 * The provider stopped the reply itself (DeepSeek's insufficient_system_resource or aborted).
 * It is a cut-off, not an answer, so the attempt fails: nothing streamed yet means a retry, a
 * started reply is continued, and a half-streamed tool call never runs.
 */
class ProviderInterruptedException(reason: String) :
    IOException("The provider stopped the reply: $reason")

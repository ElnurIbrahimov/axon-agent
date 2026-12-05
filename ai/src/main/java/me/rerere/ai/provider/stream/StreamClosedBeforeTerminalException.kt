package me.rerere.ai.provider.stream

import java.io.IOException

/**
 * The SSE stream closed cleanly WITHOUT the provider's terminal marker.
 * After partial output this is a truncated reply: the transports raise it from onClosed
 * so the turn surfaces an error instead of accepting half a sentence as a completed
 * answer (only the Responses transport used to check; the rest closed as success).
 */
class StreamClosedBeforeTerminalException :
    IOException("Stream closed before the provider's completion marker")

package me.rerere.rikkahub.data.ai.tools.local

import androidx.compose.runtime.mutableStateMapOf

/**
 * What a running `termux_run_command` has printed so far, for its card while it runs (the fast
 * bridge streams output; RUN_COMMAND only answers at the end). Keyed by the tool call id, so two
 * chats running the same command never share it. Snapshot state, so the card recomposes as it grows.
 */
internal object TermuxLive {
    const val MAX_CHARS = 4_000

    private val outputs = mutableStateMapOf<String, String>()

    fun update(key: String, text: String) {
        outputs[key] = text
    }

    fun of(key: String?): String? = key?.let { outputs[it] }

    /** The last text for [key], removed. */
    fun take(key: String): String? = outputs.remove(key)
}

/** The last [TermuxLive.MAX_CHARS] of a stream, handed on at most every [everyMs]. */
internal class LiveTail(private val everyMs: Long = 150, private val emit: (String) -> Unit) {
    private val text = StringBuilder()
    private var lastEmitMs = 0L

    fun add(bytes: ByteArray) {
        text.append(String(bytes, Charsets.UTF_8))
        if (text.length > TermuxLive.MAX_CHARS) text.delete(0, text.length - TermuxLive.MAX_CHARS)
        val now = System.currentTimeMillis()
        if (now - lastEmitMs >= everyMs) {
            lastEmitMs = now
            emit(text.toString())
        }
    }

    fun flush() {
        if (text.isNotEmpty()) emit(text.toString())
    }
}

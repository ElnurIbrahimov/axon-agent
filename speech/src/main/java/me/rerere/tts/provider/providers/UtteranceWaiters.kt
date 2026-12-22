package me.rerere.tts.provider.providers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The voice engine took no piece at all, or went quiet on one: it has to be started anew. */
internal class VoiceEngineStuckException(message: String) : IOException(message)

/** Hands each finished utterance to the request that asked for it. One listener serves the engine for its whole life. */
internal class UtteranceWaiters {
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /** How many requests wait now. */
    val count: Int get() = waiting.size

    /**
     * Runs [start] and waits for [id] to finish. The engine calls back on its own thread, also before
     * [start] has returned. Throws an [IOException] when the piece fails, and a
     * [VoiceEngineStuckException] when it never starts or takes longer than [timeoutMs].
     */
    suspend fun await(id: String, timeoutMs: Long, start: () -> Boolean) {
        val done = CompletableDeferred<Unit>()
        waiting[id] = done
        try {
            if (!start()) throw VoiceEngineStuckException("The phone's voice engine did not start")
            withTimeoutOrNull(timeoutMs) { done.await() } ?: throw VoiceEngineStuckException("The phone's voice engine did not answer")
        } finally {
            waiting.remove(id)
        }
    }

    fun finished(id: String?) {
        id?.let { waiting[it] }?.complete(Unit)
    }

    fun failed(id: String?, code: Int) {
        id?.let { waiting[it] }?.completeExceptionally(IOException("The phone's voice engine failed ($code)"))
    }

    /** The engine is being shut down: whoever still waits for it hears so now, not at its own time limit. */
    fun abandon() {
        waiting.values.forEach { it.completeExceptionally(VoiceEngineStuckException("The phone's voice engine was restarted")) }
    }
}

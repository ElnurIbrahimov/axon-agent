package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * One "ask the panel" round at a time. Closing the sheet only hid it: the models kept answering
 * (and billing), and when they finished the sheet came back. Closing now cancels the round.
 */
internal class PanelSession<S : Any>(private val scope: CoroutineScope, private val state: MutableStateFlow<S?>) {
    private var job: Job? = null

    fun <A> start(loading: S, work: suspend () -> A, failed: (Exception) -> S? = { null }, done: (A) -> S) {
        job?.cancel()
        state.value = loading
        job = scope.launch {
            state.value = try {
                done(work())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PanelSession", "panel failed", e)
                failed(e)
            }
        }
    }

    fun dismiss() {
        job?.cancel()
        job = null
        state.value = null
    }
}

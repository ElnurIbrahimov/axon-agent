package me.rerere.rikkahub.utils

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private const val TAG = "CoroutineUtils"

/**
 * Runs [block] and wraps what it returns or throws in a [Result], except a Stop: when the
 * coroutine running this has been cancelled, its cancellation is rethrown instead of becoming a
 * failure, so the caller stops instead of recording the step as failed. A failure the block
 * raised while its caller is still live (an inner timeout, a plain error, anything under
 * NonCancellable) stays a [Result.failure].
 */
suspend inline fun <T> cancellableCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        Result.failure(failure)
    }

fun <T> Flow<T>.toMutableStateFlow(
    scope: CoroutineScope,
    initial: T
): MutableStateFlow<T> {
    val stateFlow = MutableStateFlow(initial)
    scope.launch {
        runCatching {
            this@toMutableStateFlow.collect { value ->
                stateFlow.value = value
            }
        }.onFailure {
            it.printStackTrace()
            Log.e(TAG, "Error while collecting flow: ${it.message}", it)
        }
    }
    return stateFlow
}

package me.rerere.rikkahub

/**
 * Startup initializers.
 *
 * Application.onCreate() used to call a long unlisted sequence of boot sweeps inline, so the
 * startup surface was invisible (no names, no ordering contract, no measurement) and one
 * slow/new initializer could quietly extend every launch. Initializers are now declared in
 * one ordered registry with stable names; registration is measured against a hard budget.
 *
 * Each initializer is a cheap *registration* that hands its real work to AppScope/IO (the
 * functions below schedule their own off-main sweep), so this list governs ordering and
 * launch cost, not the async work itself - which is why the budget is in the tens of ms.
 */
internal class AppInitializer(
    val name: String,
    val launch: () -> Unit,
)

/** How long after the first idle main-thread moment the launch sweeps start. */
internal const val LAUNCH_SWEEP_DELAY_MS = 2_500L

/**
 * Suspends until the main thread's queue is idle (the first frame drawn and its input
 * handled), so launch work does not compete with it.
 */
internal suspend fun awaitMainThreadIdle() {
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            android.os.Looper.myQueue().addIdleHandler {
                if (continuation.isActive) continuation.resume(Unit) { _, _, _ -> }
                false
            }
        }
    }
}

/** Hard budgets so startup cost cannot creep unnoticed. */
internal object AppStartupBudget {
    /** Registering every initializer must stay far below one frame. */
    const val REGISTRATION_BUDGET_MS = 25L

    /** A single registration that exceeds this is logged as a warning. */
    const val PER_INITIALIZER_WARN_MS = 8L
}

/**
 * Runs [initializers] in their declared order and measures each registration. A throwing
 * initializer is reported through [onFailure] and does not abort the rest (boot must not be
 * all-or-nothing), matching the previous runCatching-per-sweep behaviour.
 */
internal fun measureStartupInitializers(
    initializers: List<AppInitializer>,
    clock: () -> Long,
    onMeasured: (name: String, elapsedMs: Long) -> Unit = { _, _ -> },
    onFailure: (name: String, failure: Throwable) -> Unit = { _, _ -> },
): Long {
    var total = 0L
    initializers.forEach { initializer ->
        val startedAt = clock()
        runCatching { initializer.launch() }
            .onFailure { onFailure(initializer.name, it) }
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        total += elapsed
        onMeasured(initializer.name, elapsed)
    }
    return total
}

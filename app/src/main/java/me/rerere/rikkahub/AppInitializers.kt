package me.rerere.rikkahub

import kotlinx.coroutines.launch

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

/** S11: how long the launch-sweep queue waits for one sweep before it moves on (the sweep goes on). */
internal const val LAUNCH_SWEEP_WAIT_MS = 30_000L

/**
 * S11 - the launch sweeps' work, one after another. Each sweep used to launch its own IO
 * coroutine, so about 23 of them hit the database at the same moment, just as he started to use
 * the app. A sweep that fails is reported and the next one still runs; one still running after
 * [waitMs] is left to finish on its own and the queue moves on, so a hang never holds the rest.
 */
internal class LaunchSweepQueue(private val waitMs: Long = LAUNCH_SWEEP_WAIT_MS) {
    private val work = kotlinx.coroutines.channels.Channel<Pair<String, suspend kotlinx.coroutines.CoroutineScope.() -> Unit>>(
        kotlinx.coroutines.channels.Channel.UNLIMITED,
    )
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The name of the sweep being registered now (registration is one call at a time). */
    @Volatile
    private var naming: String? = null

    /** Runs [register]; the work it queues is logged as [name]. */
    fun <T> named(name: String, register: () -> T): T {
        naming = name
        try {
            return register()
        } finally {
            naming = null
        }
    }

    /** Queues [block] behind the work already queued. */
    fun add(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        work.trySend((naming ?: "launch sweep") to block)
    }

    /**
     * Runs the queued work in order for as long as [scope] lives; only the first call starts it.
     * Each sweep runs with [scope] as its receiver, so a coroutine it launches (a workflow run it
     * resumes) is detached as it always was and never holds the queue.
     */
    fun start(
        scope: kotlinx.coroutines.CoroutineScope,
        onFailure: (name: String, failure: Throwable) -> Unit,
        onSlow: (name: String) -> Unit = {},
    ) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            for ((name, block) in work) {
                val sweep = scope.launch {
                    try {
                        block(scope)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        // Its own cancellation (a timeout inside it), not the queue's: reported, so a
                        // sweep cut short shows in the log.
                        if (scope.coroutineContext[kotlinx.coroutines.Job]?.isActive != false) onFailure(name, cancelled)
                        throw cancelled
                    } catch (failure: Throwable) {
                        onFailure(name, failure)
                    }
                }
                if (kotlinx.coroutines.withTimeoutOrNull(waitMs) { sweep.join() } == null) onSlow(name)
            }
        }
    }
}

/**
 * S10 - the chat engine is built off the main thread (resolving ChatService builds about 40
 * dependencies, which ran on Main while the first chat frames were drawn), after [gate]; only
 * [startOnMain] (the reply bubble's start) runs on [main].
 */
internal suspend fun <T> buildOffMainThenStart(
    gate: suspend () -> Unit,
    build: () -> T,
    startOnMain: (T) -> Unit,
    io: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO,
    main: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main,
) {
    gate()
    val built = kotlinx.coroutines.withContext(io) { build() }
    kotlinx.coroutines.withContext(main) { startOnMain(built) }
}

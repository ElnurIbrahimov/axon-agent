package me.rerere.rikkahub.testsupport

import android.content.Context
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestDriver
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.util.Collections

/**
 * A real WorkManager for JVM tests: synchronous executors, and every request is run by a
 * stand-in worker instead of the production one (which needs the whole Koin graph). The unique
 * work names, policies, delays and states are WorkManager's own, so a test sees exactly what
 * the production enqueue code did.
 */
internal object TestWorkManager {

    /** Input of every worker that has started, in start order. */
    val started: MutableList<androidx.work.Data> = Collections.synchronizedList(mutableListOf())

    /** When true the stand-in worker stays RUNNING until WorkManager cancels it. */
    @Volatile var park: Boolean = true

    /**
     * The coroutines of the stand-ins parked right now, held until WorkManager stops them. A
     * CoroutineWorker's future reaches its completer only through a weak reference, the completer
     * lives in the worker's coroutine, and nothing references a coroutine waiting in
     * awaitCancellation(). So a GC during a test collected a parked stand-in: the completer's
     * finalizer failed the future (FutureGarbageCollectedException) and WorkManager marked the
     * RUNNING work FAILED under a test that expected it still running.
     */
    private val parked: MutableSet<Job> = Collections.synchronizedSet(mutableSetOf())

    fun init(context: Context): WorkManager {
        started.clear()
        // A test that ended without [shutdown] (the chat rig) left its stand-ins parked; holding
        // them on would keep that test's WorkManager alive for the rest of the JVM.
        parked.clear()
        park = true
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = StandInWorker(appContext, workerParameters)
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        return WorkManager.getInstance(context)
    }

    /**
     * Test teardown: cancels every request, so a parked stand-in stops, then closes the work
     * database. Closing with a worker still RUNNING leaked it: when its future was later
     * garbage-collected WorkManager rescheduled against the closed database, and that
     * SQLException failed whichever coroutine test ran next (UncaughtExceptionsBeforeTest).
     */
    fun shutdown(context: Context) {
        WorkManager.getInstance(context).cancelAllWork().result.get()
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    fun driver(context: Context): TestDriver = WorkManagerTestInitHelper.getTestDriver(context)!!

    fun infos(context: Context, uniqueName: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(uniqueName).get()

    /** Makes the single pending request under [uniqueName] due now (network up), which starts it. */
    fun runPending(context: Context, uniqueName: String) {
        val pending = infos(context, uniqueName).single { it.state == WorkInfo.State.ENQUEUED }
        driver(context).setAllConstraintsMet(pending.id)
        driver(context).setInitialDelayMet(pending.id)
    }

    /** A model run waits for the network; this reports it connected for every waiting request. */
    fun networkUp(context: Context, uniqueName: String) {
        infos(context, uniqueName).filter { it.state == WorkInfo.State.ENQUEUED }
            .forEach { driver(context).setAllConstraintsMet(it.id) }
    }

    private class StandInWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            started += inputData
            if (park) {
                val self = currentCoroutineContext().job
                parked += self
                try {
                    awaitCancellation()
                } finally {
                    parked -= self
                }
            }
            return Result.success()
        }
    }
}

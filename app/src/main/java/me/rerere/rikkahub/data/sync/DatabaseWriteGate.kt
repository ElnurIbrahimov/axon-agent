package me.rerere.rikkahub.data.sync

import java.util.concurrent.CountDownLatch

/** Something that can stop the live database taking writes, and let it take them again. */
internal interface WriteGate {
    fun close()

    fun open()
}

/**
 * Closes the live database to writes by holding its one writer connection in a transaction that
 * never commits: every write waits, reads go on (WAL). [begin] and [end] run on a thread of the
 * gate's own, the one the transaction belongs to. A staged restore keeps it closed until the
 * process restarts and installs the restore.
 */
internal class DatabaseWriteGate(
    private val begin: () -> Unit,
    private val end: () -> Unit,
) : WriteGate {
    private var holder: Thread? = null
    private var release: CountDownLatch? = null

    val isClosed: Boolean
        @Synchronized get() = holder != null

    /** Returns once no other write can start; waits for one in progress to commit first. */
    @Synchronized
    override fun close() {
        if (holder != null) return
        val ready = CountDownLatch(1)
        val done = CountDownLatch(1)
        var failure: Throwable? = null
        val thread = Thread({
            try {
                begin()
            } catch (t: Throwable) {
                failure = t
                ready.countDown()
                return@Thread
            }
            ready.countDown()
            try {
                done.await()
            } finally {
                runCatching { end() }
            }
        }, "restore-write-gate").apply { isDaemon = true }
        thread.start()
        ready.await()
        failure?.let { throw IllegalStateException("the database could not be closed to writes", it) }
        holder = thread
        release = done
    }

    @Synchronized
    override fun open() {
        val thread = holder ?: return
        release?.countDown()
        thread.join()
        holder = null
        release = null
    }
}

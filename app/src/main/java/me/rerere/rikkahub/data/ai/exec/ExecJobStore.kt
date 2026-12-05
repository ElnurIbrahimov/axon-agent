package me.rerere.rikkahub.data.ai.exec

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * 2026-10-29 P4 - where execution jobs live.
 *
 * File-backed on purpose, and not a Room table. A job is transient runtime state: a table would drag
 * in a schema bump, a schema JSON, FORK_ONLY_DDL in ImportedDatabaseReconciler, an incognito scrub
 * target (commands are conversation-private) and a backup-coverage decision - five ratchets for data
 * we deliberately do not want to keep. The file also keeps the blast radius small if this store is
 * ever wrong: the worst case is a lost record, never a broken database.
 *
 * Writes are serialised and the whole list is rewritten (bounded at 20 records), so there is no
 * partial-append state to recover from. A corrupt file degrades to an empty list with a log line -
 * losing the job list must never take the app down with it.
 */
class ExecJobStore(context: Context) {
    // The application context only: ExecJobs keeps this store for the life of the process.
    private val context: Context = context.applicationContext ?: context


    companion object {
        private const val TAG = "ExecJobStore"
        private const val FILE_NAME = "jobs.json"
        private const val DIR_NAME = "exec"
        private const val MAX_LOG_BYTES = 256 * 1024
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()
    private val _jobs = MutableStateFlow<List<ExecJob>>(emptyList())

    /** Newest first; the UI and `exec_jobs_list` both read this. */
    val jobs: StateFlow<List<ExecJob>> = _jobs.asStateFlow()

    private val dir: File get() = File(context.filesDir, DIR_NAME).apply { mkdirs() }
    private val file: File get() = File(dir, FILE_NAME)

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock { _jobs.value = readFromDisk().sortedByDescending { it.startedAtMs } }
    }

    suspend fun record(job: ExecJob) = mutate { current ->
        val stored = job.copy(command = job.command.take(ExecJob.MAX_COMMAND_CHARS))
        (listOf(stored) + current.filterNot { it.id == stored.id })
            .sortedByDescending { it.startedAtMs }
    }

    suspend fun finish(
        id: String,
        status: ExecStatus,
        exitCode: Int? = null,
        nowMs: Long = System.currentTimeMillis(),
        /** Leave a record that was already settled (by a Stop, say) as it is. */
        onlyIfRunning: Boolean = false,
    ) = mutate { current ->
        current.map { job ->
            if (job.id != id) return@map job
            if (onlyIfRunning && job.status != ExecStatus.RUNNING) return@map job
            job.copy(
                status = status,
                exitCode = exitCode ?: job.exitCode,
                finishedAtMs = if (status.terminal) nowMs else null,
            )
        }
    }

    /** Stop/finish every running job whose surface handle matches - used when a session is killed. */
    suspend fun finishByHandle(handle: String, status: ExecStatus, exitCode: Int? = null) = mutate { current ->
        val now = System.currentTimeMillis()
        current.map { job ->
            if (job.handle != handle || job.status.terminal) return@map job
            job.copy(status = status, exitCode = exitCode ?: job.exitCode, finishedAtMs = now)
        }
    }

    /** Called after a log write so list rows can show a size without reading the file. */
    suspend fun updateBytes(id: String, bytes: Long) = mutate { current ->
        current.map { if (it.id == id) it.copy(bytes = bytes) else it }
    }

    suspend fun markOrphaned(id: String, note: String? = null) = mutate { current ->
        current.map { job ->
            if (job.id != id || job.status.terminal) return@map job
            job.copy(status = ExecStatus.ORPHANED, finishedAtMs = System.currentTimeMillis())
        }
    }

    fun get(id: String): ExecJob? = _jobs.value.firstOrNull { it.id == id }

    fun list(conversationId: String? = null, running: Boolean? = null): List<ExecJob> =
        _jobs.value.filter { job ->
            (conversationId == null || job.conversationId == conversationId) &&
                (running == null || (job.status == ExecStatus.RUNNING) == running)
        }

    // ---- logs ----

    fun logFile(id: String): File = File(dir, "$id.log")

    /**
     * Append captured output, keeping the file under [MAX_LOG_BYTES] by trimming from the head.
     *
     * The tail is what matters: a failing command says why at the end. Trimming happens after the
     * append rather than before, so a single huge write is bounded by `take` and never buffered
     * whole.
     */
    suspend fun appendLog(id: String, text: String) {
        if (text.isEmpty()) return
        withContext(Dispatchers.IO) {
            val f = logFile(id)
            runCatching {
                f.appendText(text.take(MAX_LOG_BYTES))
                if (f.length() > MAX_LOG_BYTES) {
                    val tail = f.readText().takeLast(MAX_LOG_BYTES)
                    f.writeText("...[older output dropped]\n" + tail)
                }
            }.onFailure { Log.w(TAG, "appendLog failed for $id", it) }
        }
    }

    /** Read a line range of the job's local log. Returns null when there is no log at all. */
    suspend fun readLog(id: String, fromLine: Int, maxLines: Int): ExecLogPage? = withContext(Dispatchers.IO) {
        val f = logFile(id)
        if (!f.isFile) return@withContext null
        runCatching {
            val lines = f.readLines()
            val from = (fromLine.coerceAtLeast(1) - 1).coerceAtMost(lines.size)
            val to = (from + maxLines.coerceAtLeast(1)).coerceAtMost(lines.size)
            ExecLogPage(
                lines = lines.subList(from, to),
                fromLine = from + 1,
                hasMore = to < lines.size,
                sizeBytes = f.length(),
            )
        }.onFailure { Log.w(TAG, "readLog failed for $id", it) }.getOrNull()
    }

    /** Drop records (and their logs) past the retention rule. Returns the ids removed. */
    suspend fun prune(nowMs: Long = System.currentTimeMillis()): List<String> {
        val dropped = ExecRetention.dropped(_jobs.value, nowMs)
        if (dropped.isEmpty()) return emptyList()
        mutate { ExecRetention.keep(it, nowMs) }
        withContext(Dispatchers.IO) {
            dropped.forEach { job -> runCatching { logFile(job.id).delete() } }
        }
        return dropped.map { it.id }
    }

    /** Drop a deleted conversation's jobs and their logs: they are that conversation's content. */
    suspend fun forgetConversation(conversationId: String) {
        val dropped = _jobs.value.filter { it.conversationId == conversationId }
        if (dropped.isEmpty()) return
        mutate { jobs -> jobs.filterNot { it.conversationId == conversationId } }
        withContext(Dispatchers.IO) {
            dropped.forEach { job -> runCatching { logFile(job.id).delete() } }
        }
    }

    // ---- internals ----

    private suspend fun mutate(transform: (List<ExecJob>) -> List<ExecJob>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = transform(_jobs.value)
            _jobs.value = next
            writeToDisk(next)
        }
    }

    private fun readFromDisk(): List<ExecJob> {
        if (!file.isFile) return emptyList()
        return runCatching { json.decodeFromString<List<ExecJob>>(file.readText()) }
            .onFailure { Log.w(TAG, "job list unreadable; starting empty", it) }
            .getOrDefault(emptyList())
    }

    private fun writeToDisk(jobs: List<ExecJob>) {
        runCatching {
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(jobs))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "job list write failed", it) }
    }
}

/** One page of a job's local log. */
data class ExecLogPage(
    val lines: List<String>,
    val fromLine: Int,
    val hasMore: Boolean,
    val sizeBytes: Long,
)

/**
 * Process-wide access point, set once at startup from the DI graph.
 *
 * Tools are created per turn by `LocalTools`, so they cannot receive the store through their
 * factories without threading it through every call site. A holder is the smaller change, and it is
 * the pattern the rest of the process already uses for app-scoped state (`AgentWorkspace`,
 * `TermuxIntegration`). Null means "not initialised yet" and every writer degrades to a no-op -
 * recording a job must never be able to break the tool that does real work.
 */
@SuppressLint("StaticFieldLeak") // the store holds only the application context
object ExecJobs {
    @Volatile
    var store: ExecJobStore? = null
        private set

    fun init(store: ExecJobStore) {
        this.store = store
    }

    internal fun setForTest(store: ExecJobStore?) {
        this.store = store
    }
}

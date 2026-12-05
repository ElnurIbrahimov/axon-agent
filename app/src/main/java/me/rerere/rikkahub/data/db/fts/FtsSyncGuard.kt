package me.rerere.rikkahub.data.db.fts

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Full-protocol round - crash-safe bookkeeping for the FTS write path.
 *
 * `message_fts` is indexed AFTER the authoritative conversation transaction commits (the
 * index must not outlive a rolled-back write). A process death between the commit and the
 * index call used to leave those messages unsearchable until the conversation was saved
 * again - silently, because nothing reconciles at boot. Callers mark the conversation id
 * before the write and clear it after the index lands; boot consumes whatever ids remain
 * and re-indexes exactly those conversations (see AxonApp.healPendingFtsSync).
 */
object FtsSyncGuard {

    private const val TAG = "FtsSyncGuard"
    private const val FILE_NAME = "fts-sync-pending.txt"

    private val lock = Any()

    @Volatile
    private var file: File? = null

    /** Idempotent; call once per process before the first writer runs. */
    fun init(context: Context) {
        if (file == null) {
            file = File(context.noBackupFilesDir, FILE_NAME)
        }
    }

    fun markPending(conversationId: String) {
        val f = file ?: return
        runCatching { synchronized(lock) { markPending(f, conversationId) } }
            .onFailure { Log.w(TAG, "markPending failed for $conversationId", it) }
    }

    fun clearPending(conversationId: String) {
        val f = file ?: return
        runCatching { synchronized(lock) { clearPending(f, conversationId) } }
            .onFailure { Log.w(TAG, "clearPending failed for $conversationId", it) }
    }

    /** Ids left behind by a crash between commit and index; malformed lines are dropped. */
    fun pendingIds(): List<String> {
        val f = file ?: return emptyList()
        return runCatching { synchronized(lock) { pendingIds(f) } }
            .getOrDefault(emptyList())
    }

    fun clearAll() {
        val f = file ?: return
        runCatching { synchronized(lock) { if (f.exists() && !f.delete()) Log.w(TAG, "clearAll: delete failed") } }
            .onFailure { Log.w(TAG, "clearAll failed", it) }
    }

    // ---- test seams: explicit file so the logic is unit-testable on the JVM ----

    internal fun markPending(file: File, conversationId: String) {
        val existing = readIds(file)
        if (conversationId !in existing) {
            file.appendText(conversationId + "\n")
        }
    }

    internal fun clearPending(file: File, conversationId: String) {
        val remaining = readIds(file).filter { it != conversationId }
        if (remaining.isEmpty()) {
            file.delete()
        } else {
            file.writeText(remaining.joinToString("\n") + "\n")
        }
    }

    internal fun pendingIds(file: File): List<String> = readIds(file)

    private fun readIds(file: File): List<String> {
        if (!file.exists()) return emptyList()
        return file.readLines()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && runCatching { java.util.UUID.fromString(line) }.isSuccess }
            .distinct()
    }
}

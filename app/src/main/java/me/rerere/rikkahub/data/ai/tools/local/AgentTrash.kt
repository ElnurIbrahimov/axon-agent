package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Where the agent's file deletes go. delete_file and batch_delete move their target into a
 * bucket here instead of erasing it, every overwrite keeps what it replaces here first
 * ([keepBeforeReplace]), and [purgeExpired] (the launch sweep) empties buckets older
 * than [KEEP_MS]. Under YOLO a delete runs unasked, so one injected line on a page must not be
 * able to erase anything for good.
 *
 * Lives in the app's own storage (`files/agent-trash`), which the file tools may not delete or
 * move into (see [PathSafetyGuard.checkDeleteFloor]).
 */
internal object AgentTrash {
    const val DIR = "agent-trash"
    const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val TAG = "AgentTrash"

    /** Tests point this at a temp folder; the app keeps the trash beside the agent's home. */
    @Volatile
    internal var rootOverride: File? = null

    fun root(): File = rootOverride ?: File(File(AgentWorkspace.rootPath()).parentFile, DIR)

    /**
     * Moves [target], a file or a whole folder, into a new bucket named after [nowMs] and returns
     * where it landed, or null when it could not be moved: then nothing was deleted.
     */
    fun moveIn(target: File, nowMs: Long = System.currentTimeMillis()): File? {
        val bucket = File(root(), "$nowMs-${System.nanoTime()}")
        if (!bucket.mkdirs()) {
            Log.w(TAG, "moveIn: could not create ${bucket.path}; nothing deleted")
            return null
        }
        val landed = File(bucket, target.name.ifEmpty { "item" })
        if (target.renameTo(landed)) return landed
        // Another volume (shared storage into app storage): copy first, and remove the original
        // only once the whole copy is in the trash.
        try {
            target.copyRecursively(landed, overwrite = false)
        } catch (e: IOException) {
            Log.w(TAG, "moveIn: copy into the trash failed; ${target.path} kept as it was", e)
            bucket.deleteRecursively()
            return null
        }
        if (!target.deleteRecursively()) Log.w(TAG, "moveIn: ${target.path} copied to the trash but not fully removed")
        return landed
    }

    /** Before a tool replaces [target]: a copy of what is there goes into the trash. Throws IOException when the copy failed: then nothing may be replaced. */
    fun keepBeforeReplace(target: File, nowMs: Long = System.currentTimeMillis()): File? {
        if (!target.exists()) return null
        val bucket = File(root(), "$nowMs-${System.nanoTime()}")
        if (!bucket.mkdirs()) throw IOException("no room in the trash for ${target.name}")
        val landed = File(bucket, target.name.ifEmpty { "item" })
        try { target.copyRecursively(landed, overwrite = false) } catch (e: IOException) { bucket.deleteRecursively(); throw e }
        return landed
    }

    /**
     * [keepBeforeReplace] for a document only reachable as a stream (content://): its bytes go
     * into the trash as [name]. Throws IOException when it could not be read or written: then
     * nothing may be replaced.
     */
    fun keepStreamBeforeReplace(name: String, open: () -> InputStream?, nowMs: Long = System.currentTimeMillis()): File {
        val bucket = File(root(), "$nowMs-${System.nanoTime()}")
        if (!bucket.mkdirs()) throw IOException("no room in the trash for $name")
        val landed = File(bucket, name.replace('/', '_').ifBlank { "item" })
        try {
            val input = open() ?: throw IOException("could not read $name")
            input.use { ins -> landed.outputStream().use { out -> ins.copyTo(out) } }
        } catch (e: IOException) {
            bucket.deleteRecursively()
            throw e
        }
        return landed
    }

    /** Empties the buckets older than [KEEP_MS]; returns how many went. */
    fun purgeExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val buckets = root().listFiles() ?: return 0
        var purged = 0
        for (bucket in buckets) {
            val stamp = bucket.name.substringBefore('-').toLongOrNull() ?: continue
            if (nowMs - stamp < KEEP_MS) continue
            if (bucket.deleteRecursively()) {
                purged++
            } else {
                Log.w(TAG, "purgeExpired: could not empty ${bucket.name}")
            }
        }
        return purged
    }
}

package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * An Undo button under what the agent changed in Termux.
 *
 * - `termux_write_file` / `termux_edit_file`: the file as it was (or that there was none) is kept
 *   in Axon's own storage, files up to 512 KB, 30 changes, 16 MB in all. Undo puts it back, but
 *   only while the file is still exactly what the agent wrote; a file changed since is left alone.
 * - `rm` of plain paths (absolute or `~/...`, no patterns or variables): up to 4 MB of them are
 *   archived in Termux (`~/.axon/undo/<id>.tgz`) before the command runs. Undo unpacks them, unless
 *   something now stands at one of those paths.
 *
 * Incognito chats keep nothing. Undo is the owner's own button; the model has no tool for it.
 */
internal object TermuxUndo {
    private const val TAG = "TermuxUndo"
    const val MAX_FILE_BYTES = 512 * 1024

    /** Without the fast bridge a write keeps undo only for files up to this (two reads). */
    const val MAX_FILE_BYTES_SLOW = 72_000
    private const val MAX_ENTRIES = 30
    private const val MAX_TOTAL_BYTES = 16L * 1024 * 1024
    private const val MAX_RM_KB = 4096
    const val TERMUX_DIR = "$TERMUX_HOME/.axon/undo"

    @Serializable
    data class Entry(
        val id: String,
        /** "file" or "rm". */
        val kind: String,
        val path: String,
        /** file: whether the file existed before the change. */
        val hadFile: Boolean = false,
        /** file: the SHA-256 the file had right after the change. */
        val afterSha: String? = null,
        /** rm: the paths archived, and the archive in Termux. */
        val paths: List<String> = emptyList(),
        val archive: String? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    sealed interface Outcome {
        data object Restored : Outcome
        data object ChangedSince : Outcome
        data object Gone : Outcome
        data class Failed(val reason: String) : Outcome
    }

    /** Ids undone in this process, for the button. */
    val undone = mutableStateMapOf<String, Boolean>()

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private fun dir(context: Context) = File(context.filesDir, "termux-undo").apply { mkdirs() }
    private fun indexFile(context: Context) = File(dir(context), "index.json")
    private fun blob(context: Context, id: String) = File(dir(context), "$id.bin")

    private fun load(context: Context): List<Entry> = try {
        val f = indexFile(context)
        if (f.isFile) json.decodeFromString(ListSerializer(Entry.serializer()), f.readText(Charsets.UTF_8)) else emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "undo index unreadable", e)
        emptyList()
    }

    private fun save(context: Context, entries: List<Entry>) {
        val f = indexFile(context)
        val tmp = File(f.parentFile, "index.json.tmp")
        tmp.writeText(json.encodeToString(ListSerializer(Entry.serializer()), entries), Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    /** Newest first, within the count and size limits; what falls off loses its blob. */
    private fun prune(context: Context, entries: List<Entry>): List<Entry> {
        var total = 0L
        val kept = entries.sortedByDescending { it.createdAtMs }.filterIndexed { i, e ->
            total += blob(context, e.id).length()
            i < MAX_ENTRIES && total <= MAX_TOTAL_BYTES
        }
        (entries - kept.toSet()).forEach { blob(context, it.id).delete() }
        return kept
    }

    fun get(context: Context, id: String): Entry? = load(context).firstOrNull { it.id == id }

    /** Keep the file at [path] as it was ([before]; null = there was none). Null when not kept. */
    suspend fun recordFile(context: Context, path: String, before: ByteArray?, after: ByteArray): String? {
        if (before != null && before.size > MAX_FILE_BYTES) return null
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    val id = "u_" + UUID.randomUUID().toString().replace("-", "").take(12)
                    if (before != null) blob(context, id).writeBytes(before)
                    val entry = Entry(id = id, kind = "file", path = path, hadFile = before != null, afterSha = TermuxFiles.sha256Hex(after))
                    save(context, prune(context, load(context) + entry))
                    id
                } catch (e: Exception) {
                    Log.w(TAG, "could not keep $path for undo", e)
                    null
                }
            }
        }
    }

    /**
     * The plain paths `rm` is given in [command]: absolute or `~/...`, no options, patterns or
     * variables. Empty when any target is not plain (then nothing is archived).
     */
    fun rmTargets(command: String): List<String> {
        val targets = ArrayList<String>()
        for (segment in me.rerere.rikkahub.data.ai.tools.ShellRisk.segments(command)) {
            val words = segment.words
            if (words.firstOrNull()?.substringAfterLast('/') != "rm") continue
            for (w in words.drop(1)) {
                if (w.startsWith("-")) continue
                if (w.any { it in "*?[]{}\$`" } || !(w.startsWith("/") || w.startsWith("~/"))) return emptyList()
                targets += TermuxFiles.resolve(w)
            }
        }
        return targets
    }

    /** Archives `$2...` into `$1` when they total 4 MB or less; prints rk_ok. */
    private val ARCHIVE_SCRIPT = "exec 2>/dev/null; a=\"\$1\"; shift; mkdir -p \"\$(dirname \"\$a\")\" || exit 4; " +
        "e=(); for p in \"\$@\"; do [ -e \"\$p\" ] && e+=(\"\$p\"); done; [ \${#e[@]} -gt 0 ] || exit 3; " +
        "k=\$(du -sk -- \"\${e[@]}\" | awk '{s+=\$1} END {print s+0}'); [ \"\$k\" -le $MAX_RM_KB ] || exit 3; " +
        "tar -czPf \"\$a\" -- \"\${e[@]}\" && echo rk_ok"

    /** Archive [targets] before an `rm` runs. Null when nothing was kept. */
    suspend fun recordRm(context: Context, run: TermuxScriptRunner, targets: List<String>, archiveDir: String = TERMUX_DIR): String? {
        if (targets.isEmpty() || targets.any { it.contains('\n') }) return null
        val id = "u_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val archive = "$archiveDir/$id.tgz"
        val res = run(ARCHIVE_SCRIPT, listOf(archive) + targets)
        if (res !is CaptureResult.Success || !res.stdout.contains("rk_ok")) return null
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    save(context, prune(context, load(context) + Entry(id = id, kind = "rm", path = targets.first(), paths = targets, archive = archive)))
                    id
                } catch (e: Exception) {
                    Log.w(TAG, "could not record the rm snapshot", e)
                    null
                }
            }
        }
    }

    /** Put back what change [id] replaced. */
    suspend fun undo(context: Context, id: String, run: TermuxScriptRunner = scriptRunner(context)): Outcome {
        val entry = withContext(Dispatchers.IO) { get(context, id) } ?: return Outcome.Gone
        val outcome = when (entry.kind) {
            "file" -> undoFile(context, entry, run)
            "rm" -> undoRm(entry, run)
            else -> Outcome.Failed("unknown change")
        }
        if (outcome == Outcome.Restored) {
            undone[id] = true
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    blob(context, id).delete()
                    save(context, load(context).filterNot { it.id == id })
                }
            }
        }
        return outcome
    }

    private suspend fun undoFile(context: Context, entry: Entry, run: TermuxScriptRunner): Outcome {
        val stat = run(TermuxFiles.STAT_SCRIPT, listOf(entry.path))
        if (stat !is CaptureResult.Success) return Outcome.Failed("Termux did not answer")
        val head = TermuxFiles.headerOf(stat.stdout)
        // Only a file still exactly as the agent left it is put back.
        if (head["rk_err"] != null || head["rk_sha"] != entry.afterSha) return Outcome.ChangedSince
        if (!entry.hadFile) {
            val rm = run("exec 2>/dev/null; rm -f -- \"\$1\"", listOf(entry.path))
            return if (rm is CaptureResult.Success && rm.exitCode == 0) Outcome.Restored else Outcome.Failed("could not remove it")
        }
        val before = withContext(Dispatchers.IO) { blob(context, entry.id).takeIf { it.isFile }?.readBytes() } ?: return Outcome.Gone
        return when (val w = writeTermuxBytes(run, entry.path, before, append = false)) {
            is FileTransfer.Written -> Outcome.Restored
            is FileTransfer.Failed -> Outcome.Failed(w.error)
            else -> Outcome.Failed("unexpected")
        }
    }

    private suspend fun undoRm(entry: Entry, run: TermuxScriptRunner): Outcome {
        val archive = entry.archive ?: return Outcome.Gone
        val res = run(
            "exec 2>/dev/null; a=\"\$1\"; shift; [ -f \"\$a\" ] || { echo rk_err=gone; exit 3; }; " +
                "for p in \"\$@\"; do [ -e \"\$p\" ] && { echo rk_err=exists; exit 3; }; done; " +
                "tar -xzPf \"\$a\" && rm -f -- \"\$a\" && echo rk_ok",
            listOf(archive) + entry.paths,
        )
        if (res !is CaptureResult.Success) return Outcome.Failed("Termux did not answer")
        return when {
            res.stdout.contains("rk_ok") -> Outcome.Restored
            res.stdout.contains("rk_err=exists") -> Outcome.ChangedSince
            res.stdout.contains("rk_err=gone") -> Outcome.Gone
            else -> Outcome.Failed("could not unpack")
        }
    }
}

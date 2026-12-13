package me.rerere.llamacpp

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * What one generation is asked to do with its prompt's shared start ([PromptStarts]): load the file
 * at [path] when [load], otherwise save the start there. A save may take at most [saveMaxBytes],
 * and so may a new save of a file that did not load.
 */
data class PromptStartRequest(val path: String, val load: Boolean, val saveMaxBytes: Long) {
    /** The mode nativeGenerate takes (llama_jni.cpp's START_LOAD and START_SAVE). */
    internal val mode: Int get() = if (load) 1 else 2
}

/** What a generation did with its saved start ([LlamaCppJni.TokenSink.onPromptStart]). */
enum class PromptStartOutcome(internal val code: Int) {
    /** It was loaded, and the prompt was read on from its end. */
    LOADED(1),

    /** It was saved as the prompt was read through it. */
    SAVED(2),

    /** The file failed its checks or did not load; native code deleted it. */
    DROPPED(3),

    /** It was not saved: over the room it was given, or the write failed. */
    NOT_SAVED(4);

    companion object {
        /** The number native code reports (llama_jni.cpp's START_ outcomes); null for one it does not know. */
        internal fun fromNative(code: Int): PromptStartOutcome? = entries.firstOrNull { it.code == code }
    }
}

/**
 * Saved prompt starts: what a model made of the part of a prompt every chat of an assistant shares
 * (the template's preamble, the system prompt, the tools and the first user message's opening; see
 * nativeApplyTemplate's "shared_start_tokens"), kept in [dir] so that a new chat, or a chat whose
 * prompt is read again from the start, loads it in well under a second instead of reading it again
 * at a phone's few dozen tokens a second.
 *
 * A start is saved once, as the first prompt that reads through it is read ([PromptStartRequest]),
 * and loaded by every later prompt that starts the same way while the cache serves less of it. Its
 * file is named by [key]: the model file, the llama.cpp build, the settings that shape the context's
 * cache, and the start's own tokens, so a file is never loaded where it would not hold the same
 * state; and after the model's path, so a deleted model's starts go with it ([forget]). Native code
 * checks a file whole before it reads it and deletes one that fails.
 *
 * The files take at most [budgetBytes] together: after each save the least recently used go
 * ([evictFor]). A start alone over the budget, or one that would leave less than
 * [FREE_RESERVE_BYTES] of the phone's storage free, is not saved.
 */
// usableSpace on purpose: it under-reports (clearable cache not counted), the safe side for a reserve,
// and StorageManager#getAllocatableBytes would need a Context here.
@android.annotation.SuppressLint("UsableSpace")
class PromptStarts(
    val dir: File,
    private val budgetBytes: Long = BUDGET_BYTES,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val usableBytes: () -> Long = { dir.usableSpace },
) {

    /** What [key] reads besides the start itself: the model file, the llama.cpp build ([buildCommit])
     *  and the settings that shape the context's cache ([LlamaCppJni.nativeStateSettings]). */
    data class Owner(
        val modelPath: String,
        val modelBytes: Long,
        val modelModifiedMs: Long,
        val buildCommit: String,
        val stateSettings: String,
    )

    /** A prompt's shared start: its length in tokens and the checksum of those tokens. */
    data class Start(val tokens: Int, val hash: String)

    /** The saved starts there are: how many, and their bytes together. */
    data class Summary(val count: Int, val bytes: Long)

    /** Where the start keyed [key] is kept: named after [modelPath] too when it is given, so the
     *  model's starts can go with it ([forget]). */
    fun fileFor(key: String, modelPath: String? = null): File =
        File(dir, (modelPath?.let { modelTag(it) + "-" } ?: "") + key + SUFFIX)

    /**
     * What a generation does with the start keyed [key] of the model at [modelPath]: load its file
     * when it is saved, otherwise save it there. Null when it is not saved and there is no room for
     * it ([room]), or the folder cannot be made. A saved one asked for counts as used, whether or
     * not the cache serves the start already: a chat that goes on with one assistant keeps that
     * assistant's start.
     */
    fun requestFor(key: String, modelPath: String? = null): PromptStartRequest? {
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = fileFor(key, modelPath)
        val room = room()
        val load = file.isFile
        if (!load && room <= 0) return null
        if (load) file.setLastModified(clockMs())
        return PromptStartRequest(file.path, load, room.coerceAtLeast(0L))
    }

    /** What a new start may take: the budget, and no more than leaves [FREE_RESERVE_BYTES] free. */
    fun room(): Long = minOf(budgetBytes, usableBytes() - FREE_RESERVE_BYTES)

    /** Keeps the books on what a generation did with [request]: a start loaded or saved is the one
     *  used last, and a save makes room under the budget ([evictFor]). */
    fun record(request: PromptStartRequest, outcome: PromptStartOutcome) {
        val file = File(request.path)
        when (outcome) {
            PromptStartOutcome.LOADED -> file.setLastModified(clockMs())
            PromptStartOutcome.SAVED -> {
                file.setLastModified(clockMs())
                evictFor(file)
            }
            // Native code deleted it already; gone either way.
            PromptStartOutcome.DROPPED -> file.delete()
            PromptStartOutcome.NOT_SAVED -> Unit
        }
    }

    /**
     * Deletes the least recently used starts until the rest take no more than the budget, [kept]
     * never; and what a save the process did not survive left half written.
     */
    fun evictFor(kept: File) {
        dir.listFiles()?.filter { it.name.endsWith(TEMPORARY_SUFFIX) }?.forEach { it.delete() }
        val files = startFiles().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= budgetBytes) break
            if (file == kept) continue
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    /** Deletes every saved start (the switch was turned off). */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /**
     * Deletes the starts saved for the model at [modelPath] (it was deleted): every version of the
     * file there, and what a save of one left half written. A start saved before the files were
     * named after their model cannot be told apart and ages out under the budget.
     */
    fun forget(modelPath: String) {
        val prefix = modelTag(modelPath) + "-"
        dir.listFiles()?.filter { it.isFile && it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    /** Whether nothing is kept in the folder. */
    fun isEmpty(): Boolean = dir.list().isNullOrEmpty()

    fun summary(): Summary {
        val files = startFiles()
        return Summary(files.size, files.sumOf { it.length() })
    }

    private fun startFiles(): List<File> =
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(SUFFIX) }.orEmpty()

    companion object {
        /** The folder under the app's files the starts are kept in ([folderIn]). */
        const val DIRNAME = "llama-prompt-starts"

        /** A shorter start is not saved: it reads in a few seconds anyway. */
        const val MIN_TOKENS = 256

        /** What the saved starts take together, at most. */
        const val BUDGET_BYTES = 1_000_000_000L

        /** A start is not saved when it would leave less than this of the phone's storage free. */
        const val FREE_RESERVE_BYTES = 500_000_000L

        private const val SUFFIX = ".state"

        /** What native code writes a start to before it renames it into place. */
        private const val TEMPORARY_SUFFIX = ".tmp"

        /** Bumped when what a file holds or how it is checked changes: every older file is then
         *  never asked for again, and ages out under the budget. */
        private const val FORMAT = 1

        /** The starts' folder in the app's [filesDir]. */
        fun folderIn(filesDir: File): File = File(filesDir, DIRNAME)

        /** What the files of the model at [modelPath] start with ([fileFor]): 16 hex characters of
         *  the sha256 of its path. */
        internal fun modelTag(modelPath: String): String =
            MessageDigest.getInstance("SHA-256").digest(modelPath.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }

        /**
         * The name of [start]'s file for [owner]: a sha256 over the model file's path, size and
         * modification time, the llama.cpp build, the context's state settings, and the start's
         * length and checksum. The tokens themselves are compared with the saved ones as the file
         * is loaded, so two starts with one checksum never pass for each other.
         */
        fun key(owner: Owner, start: Start): String {
            val text = listOf(
                "format=$FORMAT",
                "model=${owner.modelPath}",
                "bytes=${owner.modelBytes}",
                "modified=${owner.modelModifiedMs}",
                "build=${owner.buildCommit}",
                "state=${owner.stateSettings}",
                "start=${start.tokens}:${start.hash}",
            ).joinToString("\n")
            return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        /** The shared start an applied-template blob carries ("shared_start_tokens" and
         *  "shared_start_hash"); null when it has none. */
        fun startOf(appliedTemplateJson: String): Start? {
            val applied = JSONObject(appliedTemplateJson)
            val tokens = applied.optInt("shared_start_tokens", 0)
            val hash = applied.optString("shared_start_hash", "")
            return if (tokens > 0 && hash.isNotEmpty()) Start(tokens, hash) else null
        }
    }
}

package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** What a tool may do with what is already at the target it writes. */
internal sealed interface ReplaceCheck {
    /** Go ahead; [keptAt] is where the old content went in the agent trash (null: nothing was there). */
    data class Go(val keptAt: File?) : ReplaceCheck

    /** Refuse with this envelope code and detail; nothing was touched. */
    data class Refuse(val code: String, val detail: String) : ReplaceCheck
}

/**
 * A local [target]: refused when it exists and [overwrite] is off, or when the delete floor
 * protects it; otherwise a copy of it goes to the agent trash before anything replaces it.
 */
internal fun localReplaceCheck(target: File, overwrite: Boolean): ReplaceCheck {
    if (!target.exists()) return ReplaceCheck.Go(null)
    // Every caller writes a file: a folder there would be copied whole into the trash, then the write fails.
    if (target.isDirectory) {
        return ReplaceCheck.Refuse("is_directory", "'${target.path}' is a folder, not a file. Give the file's own path.")
    }
    if (!overwrite) return ReplaceCheck.Refuse("file_exists", FM_REPLACE_REFUSAL)
    PathSafetyGuard.checkDeleteFloor(target.path)?.let { return ReplaceCheck.Refuse(it.code, it.detail) }
    return try {
        ReplaceCheck.Go(AgentTrash.keepBeforeReplace(target))
    } catch (e: IOException) {
        ReplaceCheck.Refuse("trash_failed", trashFailedDetail(e))
    }
}

/**
 * A document reached only as a stream (a content:// URI, which a write truncates in place): one
 * that holds data is refused unless [overwrite], otherwise its bytes go to the agent trash as
 * [name] first. It is empty only when its stream reads nothing, or when it cannot be opened and
 * [providerSaysEmpty] (the provider's own answer: missing or 0 bytes) says so. FileNotFoundException
 * is Android's catch-all for any failed provider open (an offline cloud tree too), so on its own it
 * proves nothing. A SecurityException propagates (the caller answers "not granted"). [floor] is the
 * delete floor for what would be replaced, asked only when something is there to replace.
 */
internal fun streamReplaceCheck(
    name: String,
    overwrite: Boolean,
    providerSaysEmpty: () -> Boolean = { false },
    floor: () -> PathSafetyGuard.Violation? = { null },
    open: () -> InputStream?,
): ReplaceCheck {
    fun askProvider(): Boolean = try {
        !providerSaysEmpty()
    } catch (e: SecurityException) {
        throw e
    } catch (_: Exception) {
        true
    }
    val holdsData = try {
        open()?.use { it.read() >= 0 } ?: askProvider()
    } catch (_: FileNotFoundException) {
        askProvider()
    } catch (_: IOException) {
        // Unreadable is not empty: treat it as holding data, so only a kept copy lets it go.
        true
    }
    if (!holdsData) return ReplaceCheck.Go(null)
    if (!overwrite) return ReplaceCheck.Refuse("file_exists", FM_REPLACE_REFUSAL)
    floor()?.let { return ReplaceCheck.Refuse(it.code, it.detail) }
    return try {
        ReplaceCheck.Go(AgentTrash.keepStreamBeforeReplace(name, open))
    } catch (e: IOException) {
        ReplaceCheck.Refuse("trash_failed", trashFailedDetail(e))
    }
}

/** The display name to keep a content:// document under: its last path part, decoded. */
internal fun contentDocName(raw: String): String {
    val last = runCatching { java.net.URLDecoder.decode(raw.substringAfterLast('/'), "UTF-8") }
        // A broken %-escape keeps the name as written. android.util.Log is not mocked on the JVM.
        .onFailure { runCatching { android.util.Log.w("ReplaceCheck", "'$raw' does not decode; its trash copy keeps the name as written", it) } }
        .getOrDefault(raw)
    return last.substringAfterLast('/').substringAfterLast(':').ifBlank { "document" }
}

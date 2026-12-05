package me.rerere.rikkahub.costguards

import kotlinx.serialization.json.Json
import java.io.File

/**
 * Persists the last announced budget level per conversation so the user sees each cap
 * crossing at most once. Same lifecycle pattern as the other small file stores in the app:
 * [init] with a path at startup, everything else is synchronous and lock-guarded; a corrupt
 * or missing file simply boots empty. Not backed up - it only suppresses duplicate alerts.
 */
object BudgetAlertStateStore {

    private val json = Json { ignoreUnknownKeys = true }

    private val lock = Any()

    @Volatile
    private var file: File? = null

    private var levels: MutableMap<String, String> = mutableMapOf()

    /**
     * The JSON read ran on the MAIN thread during AxonApp.onCreate
     * (before Koin). init now only records the path; the first access loads lazily.
     */
    @Volatile
    private var loaded = false

    fun init(file: File) {
        synchronized(lock) {
            this.file = file
            loaded = false
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val target = file ?: return
        levels = load(target)
        loaded = true
    }

    fun lastAnnounced(conversationId: String): TokenBudgetTracker.BudgetStatus? =
        synchronized(lock) {
            ensureLoaded()
            levels[conversationId]?.let { name ->
                runCatching { TokenBudgetTracker.BudgetStatus.valueOf(name) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            }
        }

    fun set(conversationId: String, status: TokenBudgetTracker.BudgetStatus) {
        synchronized(lock) {
            ensureLoaded()
            levels[conversationId] = status.name
            persist()
        }
    }

    fun clear(conversationId: String) {
        synchronized(lock) {
            ensureLoaded()
            if (levels.remove(conversationId) != null) persist()
        }
    }

    private fun load(file: File): MutableMap<String, String> = runCatching {
        if (!file.exists()) return@runCatching mutableMapOf()
        json.decodeFromString<Map<String, String>>(file.readText(Charsets.UTF_8)).toMutableMap()
    }.getOrDefault(mutableMapOf())

    private fun persist() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            val bytes = json.encodeToString(levels)
            tmp.writeText(bytes, Charsets.UTF_8)
            // Rename-overwrite (rename(2) is atomic on
            // Android; the old delete-then-rename lost the suppression state entirely when
            // a crash landed between the two). Mirrors McpTelemetryStore's fallback.
            if (!tmp.renameTo(target)) {
                target.writeText(bytes, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

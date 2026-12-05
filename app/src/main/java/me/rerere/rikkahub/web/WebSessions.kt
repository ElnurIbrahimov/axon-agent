package me.rerere.rikkahub.web

import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Named, individually revocable web sessions.
 *
 * Before this, the web server issued one anonymous 24h JWT per login and kept no device
 * identity: "log out" could only rotate the global auth salt (killing every browser), and
 * the settings screen could not say WHAT was connected or revoke just one of it. Each
 * successful login now creates a session record (id, device name derived from the browser's
 * User-Agent, created/last-seen timestamps) whose id rides inside the JWT as the `sid`
 * claim. The request gate refuses a token whose session no longer exists, so revoking one
 * device leaves the others working.
 *
 * Persistence is a small JSON file next to the auth salt: in-memory cached on read, written
 * through a temp file + rename so a crash cannot leave a truncated document that bricks the
 * auth gate (a failed write only costs the newest timestamp).
 *
 * Tokens minted by an older build carry no `sid`; they are accepted until they expire
 * (≤24h) so an update does not log every browser out, while a global revoke still kills
 * them through the salt rotation.
 */
class WebSessions(
    private val file: File,
    private val json: Json = JsonInstant,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class Session(
        val id: String,
        val name: String,
        val createdAt: Long,
        val lastSeenAt: Long,
    )

    @Serializable
    private data class Document(val sessions: List<Session> = emptyList())

    private val lock = Any()
    private var cached: List<Session>? = null
    /** [fileStamp] when [cached] was read or written; a different stamp means another writer. */
    private var cachedStamp: Long = Long.MIN_VALUE

    /** Changes whenever the file is rewritten (time and size), so a revoke made elsewhere is seen. */
    private fun fileStamp(): Long = if (file.isFile) file.lastModified() * 31 + file.length() else 0L

    /** Newest-last list; the UI renders it newest-first. */
    fun list(): List<Session> = synchronized(lock) { load().sortedBy { it.createdAt } }

    fun create(name: String): Session = synchronized(lock) {
        val timestamp = now()
        val session = Session(
            id = UUID.randomUUID().toString(),
            name = name.trim().take(MAX_NAME_CHARS).ifBlank { DEFAULT_NAME },
            createdAt = timestamp,
            lastSeenAt = timestamp,
        )
        val next = (load() + session).sortedBy { it.createdAt }.takeLast(MAX_SESSIONS)
        persist(next)
        session
    }

    /**
     * True when [id] still names a live session (the request gate calls this on every
     * authenticated request). [lastSeenAt] is persisted at most once per
     * [TOUCH_INTERVAL_MS] so streaming/read traffic cannot turn into disk churn.
     */
    fun touch(id: String): Boolean = synchronized(lock) {
        val current = load()
        val match = current.firstOrNull { it.id == id } ?: return@synchronized false
        val timestamp = now()
        if (timestamp - match.lastSeenAt >= TOUCH_INTERVAL_MS) {
            persist(current.map { if (it.id == id) it.copy(lastSeenAt = timestamp) else it })
        }
        true
    }

    /** Revoke exactly one device. Returns false when it was already gone. */
    fun revoke(id: String): Boolean = synchronized(lock) {
        val current = load()
        if (current.none { it.id == id }) return@synchronized false
        persist(current.filterNot { it.id == id })
        true
    }

    /** Revoke every session (the global "log out everywhere" path). */
    fun revokeAll() = synchronized(lock) { persist(emptyList()) }

    private fun load(): List<Session> {
        // A copy of this list that another instance rewrote (the settings screen used to keep its
        // own) is reloaded instead of trusted: a revoked browser must stop working at once.
        cached?.takeIf { cachedStamp == fileStamp() }?.let { return it }
        val loaded = runCatching {
            file.takeIf { it.isFile }
                ?.readText()
                ?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString(Document.serializer(), it).sessions }
        }.getOrNull() ?: emptyList()
        cached = loaded
        cachedStamp = fileStamp()
        return loaded
    }

    private fun persist(sessions: List<Session>) {
        cached = sessions
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(json.encodeToString(Document.serializer(), Document(sessions)))
            if (!temp.renameTo(file)) {
                file.writeText(temp.readText())
                temp.delete()
            }
            cachedStamp = fileStamp()
        }
    }

    companion object {
        internal const val FILE_NAME = "web_sessions"
        internal const val MAX_SESSIONS = 20
        internal const val MAX_NAME_CHARS = 80
        internal const val TOUCH_INTERVAL_MS = 60_000L
        private const val DEFAULT_NAME = "Browser"
    }
}

/**
 * Derives a human-readable device name from a User-Agent header, for the sessions list.
 * Deliberately conservative (no fingerprinting beyond the UA string the browser already
 * sends) and never blank so the settings screen always has something to show/revoke.
 */
internal fun deviceNameFromUserAgent(userAgent: String?): String {
    val ua = userAgent.orEmpty()
    if (ua.isBlank()) return "Browser"
    val browser = when {
        ua.contains("Edg/") -> "Edge"
        ua.contains("OPR/") || ua.contains("Opera") -> "Opera"
        ua.contains("Firefox/") -> "Firefox"
        ua.contains("Chrome/") || ua.contains("CriOS/") -> "Chrome"
        ua.contains("Safari/") -> "Safari"
        else -> "Browser"
    }
    val os = when {
        ua.contains("Android") -> "Android"
        ua.contains("iPhone") || ua.contains("iPad") -> "iOS"
        ua.contains("Windows") -> "Windows"
        ua.contains("Mac OS X") -> "macOS"
        ua.contains("Linux") -> "Linux"
        else -> null
    }
    return if (os == null) browser else "$browser on $os"
}

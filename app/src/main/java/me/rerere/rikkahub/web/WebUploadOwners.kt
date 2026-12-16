package me.rerere.rikkahub.web

import android.util.Log
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "WebUploadOwners"

/** How long an upload counts as a fresh draft attachment its browser may remove without the phone. */
internal const val FRESH_DRAFT_UPLOAD_MILLIS = 24L * 60 * 60 * 1000

/**
 * W6 - which browser session uploaded which file, for this run of the server. Kept in memory only:
 * after a restart nobody owns an older upload, so deleting it asks the phone again (the safe side).
 * Bounded: the oldest entries go first.
 */
class WebUploadOwners(private val maxEntries: Int = 512) {
    private val owners = object : LinkedHashMap<Long, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean =
            size > maxEntries
    }

    fun record(fileId: Long, sessionId: String) {
        synchronized(owners) { owners[fileId] = sessionId }
    }

    fun ownerOf(fileId: Long): String? = synchronized(owners) { owners[fileId] }

    fun forget(fileId: Long) {
        synchronized(owners) { owners.remove(fileId) }
    }
}

/**
 * W6 - removing an attachment from the composer deleted the upload behind a phone tap, like any
 * destructive web action. Deleting your own draft upload is not destructive: it may go without the
 * phone when the caller's session uploaded it in this server run, it is under a day old, and
 * nothing uses it ([referenced]: the phone's Files -> Clean notion of "in use", only asked once the
 * cheap checks pass). A scan that fails counts as "in use". Anything else still needs the phone.
 */
internal suspend fun draftUploadDeletableWithoutPhone(
    ownerSessionId: String?,
    callerSessionId: String?,
    createdAtMillis: Long,
    nowMillis: Long,
    referenced: suspend () -> Boolean,
): Boolean {
    if (ownerSessionId == null || ownerSessionId != callerSessionId) return false
    if (nowMillis - createdAtMillis !in 0 until FRESH_DRAFT_UPLOAD_MILLIS) return false
    val inUse = try {
        referenced()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { Log.w(TAG, "the in-use scan failed; deleting the upload asks the phone", e) }
        true
    }
    return !inUse
}

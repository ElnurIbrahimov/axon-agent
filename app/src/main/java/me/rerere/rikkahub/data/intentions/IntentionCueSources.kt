package me.rerere.rikkahub.data.intentions

import android.app.Notification
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.bootRestoreGate
import org.koin.core.context.GlobalContext

private const val TAG = "IntentionCueSources"

/**
 * The live cue sources that run on hot paths (memory plan 2). They match against the in-memory
 * snapshot and touch nothing else unless a cue matched; nothing they read is stored.
 * - person: every posted notification (from the notification listener);
 * - app: every foreground change (from the accessibility service, only while an app cue is armed);
 * - topic: his message in an interactive chat (from ChatService).
 * Wi-Fi + charging, calendar and place cues come in through IntentionCueWorker, the hourly
 * commitment nudge pass and IntentionReceiver.
 */
object IntentionCueSources {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * A posted notification. Ongoing ones and Axon's own are skipped; with no person cue armed it
     * returns before reading the notification. Never throws (it runs inside the listener).
     */
    fun onNotificationPosted(packageName: String, notification: Notification, ongoing: Boolean, ownPackage: String) {
        if (ongoing || packageName == ownPackage) return
        try {
            if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
            val snapshot = IntentionCueRegistry.snapshot
            if (snapshot != null && snapshot.person.isEmpty()) return
            if (!PersonCueMatcher.mayBeMessage(packageName, notification)) return
            val sender = PersonCueMatcher.senderOf(PersonCueMatcher.signalOf(packageName, notification)) ?: return
            val atMs = System.currentTimeMillis()
            if (snapshot != null) {
                val hits = snapshot.person.filter { PersonCueMatcher.matches(it.second, sender) }.map { it.first.commitmentId }
                if (hits.isNotEmpty()) fire(hits, CueMatch.Person(atMs))
                return
            }
            // First notification after a process start, before the snapshot loaded: load it off
            // the main thread (the sender stays in memory only for this check).
            scope.launch {
                try {
                    bootRestoreGate.await()
                    val intentions = GlobalContext.getOrNull()?.getOrNull<Intentions>() ?: return@launch
                    val hits = intentions.armedSnapshot()
                        .filter { PersonCueMatcher.matches(it.second, sender) }
                        .map { it.first.commitmentId }
                    if (hits.isNotEmpty()) fireNow(hits, CueMatch.Person(atMs))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "person cue check failed", e)
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "person cue check failed for $packageName", e)
        }
    }

    /** A new foreground app (the accessibility service calls this only while an app cue is armed). */
    fun onForegroundApp(packageName: String) {
        val snapshot = IntentionCueRegistry.snapshot ?: return
        val hits = snapshot.app.filter { it.second.pkg == packageName }.map { it.first.commitmentId }
        if (hits.isNotEmpty()) fire(hits, CueMatch.App(System.currentTimeMillis()))
    }

    /**
     * His latest message in an interactive, non-incognito chat: one volatile system line per
     * armed topic cue it touches, or null. Also stamps open intentions it mentions as seen.
     * Never throws (a failure costs the line, never the turn).
     */
    suspend fun onOwnerTurn(message: String?): String? {
        if (message.isNullOrBlank()) return null
        return try {
            val intentions = GlobalContext.getOrNull()?.getOrNull<Intentions>() ?: return null
            intentions.onOwnerMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "topic cue check failed", e)
            null
        }
    }

    private fun fire(commitmentIds: List<String>, match: CueMatch) {
        scope.launch {
            try {
                bootRestoreGate.await()
                fireNow(commitmentIds, match)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cue fire failed", e)
            }
        }
    }

    private suspend fun fireNow(commitmentIds: List<String>, match: CueMatch) {
        val firer = GlobalContext.getOrNull()?.getOrNull<IntentionFirer>() ?: return
        for (id in commitmentIds) firer.onMatch(id, match)
    }
}

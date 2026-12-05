package me.rerere.rikkahub.data.intentions

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.bootRestoreGate
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Intentions' manifest receiver (not exported; explicit PendingIntents only):
 * - the reminder's Done / Not now / Never, and swiping it away (counted as not now);
 * - place geofence arrivals from Play Services, also after the process died.
 */
class IntentionReceiver : BroadcastReceiver(), KoinComponent {

    private val intentions: Intentions by inject()
    private val firer: IntentionFirer by inject()

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_ANSWER -> onAnswer(context, intent)
            PlaceCues.ACTION_GEOFENCE -> onGeofence(intent)
        }
    }

    private fun onAnswer(context: Context, intent: Intent) {
        val commitmentId = intent.getStringExtra(EXTRA_COMMITMENT_ID) ?: return
        val answer = intent.getStringExtra(EXTRA_ANSWER) ?: return
        val now = System.currentTimeMillis()
        val event = when (answer) {
            ANSWER_DONE -> CueEvent.Done
            ANSWER_NOT_NOW, ANSWER_DISMISSED -> CueEvent.NotNow(now)
            ANSWER_NEVER -> CueEvent.Never
            else -> return
        }
        if (answer != ANSWER_DISMISSED) IntentionFirer.cancel(context, commitmentId)
        val pending = goAsync()
        scope.launch {
            try {
                // Never touch the database while a staged restore install is pending.
                bootRestoreGate.await()
                intentions.answer(commitmentId, event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "answer $answer for $commitmentId not saved", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun onGeofence(intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            Log.w(TAG, "geofence event error ${event.errorCode}")
            return
        }
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_ENTER) return
        val ids = event.triggeringGeofences.orEmpty().mapNotNull { PlaceCues.commitmentIdOf(it.requestId) }
        if (ids.isEmpty()) return
        val atMs = System.currentTimeMillis()
        val pending = goAsync()
        scope.launch {
            try {
                bootRestoreGate.await()
                for (id in ids) firer.onMatch(id, CueMatch.Place(atMs))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "place cue arrival not handled", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "IntentionReceiver"
        const val ACTION_ANSWER = "me.rerere.rikkahub.intentions.ANSWER"
        const val EXTRA_COMMITMENT_ID = "intention_commitment_id"
        const val EXTRA_ANSWER = "intention_answer"
        const val ANSWER_DONE = "done"
        const val ANSWER_NOT_NOW = "not_now"
        const val ANSWER_NEVER = "never"
        const val ANSWER_DISMISSED = "dismissed"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * One PendingIntent per commitment and answer: the data URI keeps them apart (extras do not
         * make PendingIntents distinct, so a shared request code would hand one reminder's
         * buttons another's commitment).
         */
        fun answerIntent(context: Context, commitmentId: String, answer: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, IntentionReceiver::class.java)
                    .setAction(ACTION_ANSWER)
                    .setData("axon-intention://$answer/${android.net.Uri.encode(commitmentId)}".toUri())
                    .putExtra(EXTRA_COMMITMENT_ID, commitmentId)
                    .putExtra(EXTRA_ANSWER, answer),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}

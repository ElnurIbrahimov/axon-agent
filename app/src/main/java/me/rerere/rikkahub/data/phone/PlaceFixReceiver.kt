package me.rerere.rikkahub.data.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.location.LocationResult
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.bootRestoreGate

/**
 * Receives the places log's fused location fixes. Play Services delivers them through the
 * PendingIntent [PlaceVisitTracker.start] registered, also after the process died, so this is a
 * manifest receiver (not exported: the only sender is Play Services through that PendingIntent).
 * The fixes go straight into the dwell clustering and are not kept.
 */
class PlaceFixReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PlaceVisitTracker.ACTION_FIX) return
        val result = LocationResult.extractResult(intent) ?: return
        val fixes = result.locations
            .map { PlaceFix(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy else Float.NaN, it.time) }
            .sortedBy { it.atMs }
        if (fixes.isEmpty()) return
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                // The places tables live in the restored database; wait for a staged restore.
                bootRestoreGate.await()
                for (fix in fixes) PlaceVisitTracker.onFix(app, fix.lat, fix.lng, fix.accuracyM, fix.atMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "place fix failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "PlaceFixReceiver"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

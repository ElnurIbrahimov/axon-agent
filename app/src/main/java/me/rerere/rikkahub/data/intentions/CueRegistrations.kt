package me.rerere.rikkahub.data.intentions

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.ai.tools.local.hasCalendarReadPermission
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity

private const val TAG = "IntentionCues"

/** A cue that finished within this long still has its work or geofence removed on each sync. */
private const val RETIRED_RECHECK_MS = 7L * 24 * 60 * 60 * 1000

/**
 * The OS side of the armed cues:
 * - Wi-Fi + charging: one unique OneTimeWork per cue that the OS starts when both hold;
 * - place: a 150 m geofence per cue on its known place;
 * - availability: whether the phone can watch for each armed cue (notification access, the
 *   accessibility service, calendar permission, background location and the place itself).
 * App cues need nothing here: the snapshot tells the accessibility hook how many are armed.
 */
class AndroidCueRegistrar(
    private val context: Context,
    private val places: PhoneLogDao,
) : CueRegistrar {

    override suspend fun sync(rows: List<IntentionCueEntity>): Map<String, Boolean> {
        val now = System.currentTimeMillis()
        val availability = HashMap<String, Boolean>()
        val armedPlaces = ArrayList<Pair<IntentionCueEntity, CueSpec>>()
        val otherPlaceIds = ArrayList<String>()
        for (row in rows) {
            val armed = row.state == CueStates.ARMED
            // Old finished cues were cleaned up when they finished; only recent ones are re-checked.
            val justRetired = row.state in CueStates.TERMINAL && now - row.updatedAt < RETIRED_RECHECK_MS
            if (row.cueType == CueTypes.WIFI_CHARGING) {
                // A fired row is left alone: the worker that fired it is the one running.
                if (armed) {
                    val delayMs = ((row.cooldownUntil ?: 0L) - now).coerceAtLeast(0L)
                    IntentionCueWorker.enqueueWifi(context, row.commitmentId, delayMs)
                } else if (justRetired) {
                    IntentionCueWorker.cancelWifi(context, row.commitmentId)
                }
            } else if (row.cueType == CueTypes.PLACE) {
                val spec = row.spec()
                if (armed && spec != null) {
                    armedPlaces.add(row to spec)
                } else if (row.state !in CueStates.TERMINAL || justRetired) {
                    otherPlaceIds.add(row.commitmentId)
                }
            }
            if (armed && row.cueType != CueTypes.PLACE) availability[row.commitmentId] = canWatch(row.cueType)
        }
        availability.putAll(PlaceCues.sync(context, places, armedPlaces, otherPlaceIds))
        return availability
    }

    private fun canWatch(type: String): Boolean = when (type) {
        CueTypes.PERSON -> NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        CueTypes.APP -> AccessibilityServiceHandle.isEnabledInSettings(context)
        CueTypes.CALENDAR -> hasCalendarReadPermission(context)
        else -> true
    }
}

/** One place geofence, before Play Services builds it (kept plain so it can be checked). */
data class PlaceFence(val requestId: String, val lat: Double, val lng: Double, val radiusM: Float)

/** Place cues: GeofencingClient fences on known places, with their own PendingIntent and ids. */
object PlaceCues {
    const val RADIUS_M = 150f
    const val REQUEST_PREFIX = "intention:"
    const val ACTION_GEOFENCE = "me.rerere.rikkahub.intentions.GEOFENCE"
    private const val REQUEST_CODE = 7_521
    private const val TIMEOUT_MS = 10_000L

    fun requestId(commitmentId: String) = REQUEST_PREFIX + commitmentId

    /** The commitment behind a geofence request id; null for anyone else's fence. */
    fun commitmentIdOf(requestId: String): String? =
        requestId.takeIf { it.startsWith(REQUEST_PREFIX) }?.removePrefix(REQUEST_PREFIX)?.takeIf { it.isNotEmpty() }

    /** The fence for an armed place cue: its known place, 150 m; null when the place is gone. */
    fun fenceFor(commitmentId: String, spec: CueSpec, places: List<KnownPlaceEntity>): PlaceFence? {
        val place = places.firstOrNull { it.placeKey == spec.placeKey } ?: return null
        return PlaceFence(requestId(commitmentId), place.lat, place.lng, RADIUS_M)
    }

    /** Geofencing needs fine location, and background location from Android 10. */
    fun hasPermission(context: Context): Boolean {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.ACCESS_FINE_LOCATION))) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return PermissionHelper.hasRuntime(context, listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }
        return true
    }

    /**
     * Adds a fence for each armed place cue and removes the others'. Returns availability per armed
     * cue: false without the permission, without the known place, or when Play Services refused.
     */
    @SuppressLint("MissingPermission")
    suspend fun sync(
        context: Context,
        places: PhoneLogDao,
        armed: List<Pair<IntentionCueEntity, CueSpec>>,
        otherIds: List<String>,
    ): Map<String, Boolean> {
        if (armed.isEmpty() && otherIds.isEmpty()) return emptyMap()
        val app = context.applicationContext
        if (otherIds.isNotEmpty() && hasPermission(app)) remove(app, otherIds)
        if (armed.isEmpty()) return emptyMap()
        if (!hasPermission(app)) {
            Log.i(TAG, "place cues need fine and background location; shown as unavailable")
            return armed.associate { it.first.commitmentId to false }
        }
        val known = places.allPlaces()
        val fences = armed.mapNotNull { (row, spec) -> fenceFor(row.commitmentId, spec, known) }
        val added = fences.isNotEmpty() && add(app, fences)
        val fenced = if (added) fences.mapTo(HashSet()) { it.requestId } else emptySet()
        return armed.associate { (row, _) -> row.commitmentId to (requestId(row.commitmentId) in fenced) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun add(context: Context, fences: List<PlaceFence>): Boolean {
        val request = GeofencingRequest.Builder()
            // No fire on registering: arriving is the cue, being there already is not.
            .setInitialTrigger(0)
            .addGeofences(fences.map { it.toGeofence() })
            .build()
        return try {
            withTimeoutOrNull(TIMEOUT_MS) {
                // Checked by the caller (hasPermission); lint cannot see it.
                LocationServices.getGeofencingClient(context).addGeofences(request, pendingIntent(context)).await()
                true
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "place cue geofences not added", e)
            false
        }
    }

    private suspend fun remove(context: Context, commitmentIds: List<String>) {
        try {
            withTimeoutOrNull(TIMEOUT_MS) {
                LocationServices.getGeofencingClient(context).removeGeofences(commitmentIds.map { requestId(it) }).await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "place cue geofences not removed", e)
        }
    }

    private fun PlaceFence.toGeofence(): Geofence = Geofence.Builder()
        .setRequestId(requestId)
        .setCircularRegion(lat, lng, radiusM)
        .setExpirationDuration(Geofence.NEVER_EXPIRE)
        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
        .build()

    /** MUTABLE: Play Services adds the geofencing event to this intent. */
    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, IntentionReceiver::class.java).setAction(ACTION_GEOFENCE),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )
}

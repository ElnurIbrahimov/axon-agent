package me.rerere.rikkahub.data.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import org.koin.core.context.GlobalContext

private const val TAG = "PlaceVisitTracker"

/**
 * The places log (place_visit + known_place): visits only, never a GPS trail. Fused location
 * delivers a fix to [PlaceFixReceiver] after about 100 m of movement (at most every ~10 min, at
 * balanced power); each fix is folded into the one candidate kept in SharedPreferences and then
 * dropped. A stay of 15 min or more within 150 m becomes a visit.
 */
object PlaceVisitTracker {
    const val ACTION_FIX = "me.rerere.rikkahub.phone.PLACE_FIX"
    const val SOURCE_FUSED = "fused"
    const val INTERVAL_MS = 10 * 60_000L
    const val MIN_DISTANCE_M = 100f

    private const val REQUEST_CODE = 7_310
    private const val REQUEST_TIMEOUT_MS = 10_000L
    private const val MAX_LABEL = 80
    private const val MAX_SEGMENTS = 64
    private const val SEGMENT_KEEP_MS = 14L * 24 * 60 * 60_000L

    internal const val PREFS = "place_visit_tracker"
    private const val KEY_LAT = "cand_lat"
    private const val KEY_LNG = "cand_lng"
    private const val KEY_FIRST = "cand_first_at"
    private const val KEY_LAST = "cand_last_at"
    private const val KEY_FIXES = "cand_fixes"
    private const val KEY_RUNNING_SINCE = "running_since"
    private const val KEY_SEGMENTS = "running_segments"

    /** Everything the tracker may keep in its prefs: the candidate and its own on/off times. No fix list. */
    internal val STATE_KEYS = setOf(KEY_LAT, KEY_LNG, KEY_FIRST, KEY_LAST, KEY_FIXES, KEY_RUNNING_SINCE, KEY_SEGMENTS)

    private val lock = Mutex()

    /**
     * Starts location updates when the places switch is on and location plus background location
     * are granted. Idempotent (the same PendingIntent replaces the earlier request). False when
     * refused or when the request failed.
     */
    @SuppressLint("MissingPermission")
    suspend fun start(context: Context): Boolean {
        val app = context.applicationContext
        val settings = PhoneLogGate.settings()
        if (settings == null || !settings.memoryPlacesVisited) {
            Log.i(TAG, "places log is off; not tracking")
            return false
        }
        // Checked right here: lint cannot see it, hence the MissingPermission suppression.
        if (!hasPermissions(app)) {
            Log.w(TAG, "places log needs location and background location; not tracking")
            markStopped(app, System.currentTimeMillis())
            return false
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, INTERVAL_MS)
            .setMinUpdateDistanceMeters(MIN_DISTANCE_M)
            .build()
        val ok = try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                LocationServices.getFusedLocationProviderClient(app)
                    .requestLocationUpdates(request, fixIntent(app))
                    .await()
                true
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "requestLocationUpdates failed", e)
            false
        }
        if (!ok) {
            Log.w(TAG, "location updates were not registered")
            return false
        }
        markStarted(app, System.currentTimeMillis())
        return true
    }

    /** Stops location updates and drops the stay in progress (nothing more is logged). */
    fun stop(context: Context) {
        val app = context.applicationContext
        val pending = existingFixIntent(app)
        if (pending != null) {
            try {
                LocationServices.getFusedLocationProviderClient(app)
                    .removeLocationUpdates(pending)
                    .addOnFailureListener { Log.w(TAG, "removeLocationUpdates failed", it) }
                    .addOnCompleteListener { pending.cancel() }
            } catch (e: RuntimeException) {
                Log.w(TAG, "removeLocationUpdates failed", e)
                pending.cancel()
            }
        }
        markStopped(app, System.currentTimeMillis())
    }

    /**
     * Re-requests updates when the switch is on: a reboot, an update or a force-stop drops them.
     * With [onlyIfMissing] it does nothing while the request's PendingIntent is still alive, so a
     * process woken by a fix does not re-request.
     */
    suspend fun resumeIfEnabled(context: Context, onlyIfMissing: Boolean) {
        val app = context.applicationContext
        if (onlyIfMissing && existingFixIntent(app) != null) return
        val settings = PhoneLogGate.settings() ?: return
        if (!settings.memoryPlacesVisited) return
        start(app)
    }

    /** One fix from [PlaceFixReceiver]. Reads the switch and the automations pause at write time. */
    suspend fun onFix(context: Context, lat: Double, lng: Double, accuracyM: Float, atMs: Long) {
        val app = context.applicationContext
        val settings = PhoneLogGate.settings()
        val dao = GlobalContext.getOrNull()?.getOrNull<PhoneLogDao>()
        if (settings == null || dao == null) {
            Log.w(TAG, "fix arrived before the app was ready; dropped")
            return
        }
        if (!settings.memoryPlacesVisited) {
            // Updates outlived the switch (a stop that never reached Play Services): end them.
            stop(app)
            return
        }
        handleFix(app, dao, PhoneLogGate.placesOn(settings, System.currentTimeMillis()), PlaceFix(lat, lng, accuracyM, atMs))
    }

    /**
     * Folds one fix into the candidate and writes the visit it closes. With [enabled] false
     * (switch off or automations paused) nothing is written and a stay in progress is dropped.
     */
    internal suspend fun handleFix(
        context: Context,
        dao: PhoneLogDao,
        enabled: Boolean,
        fix: PlaceFix,
        zone: ZoneId = ZoneId.systemDefault(),
        geocode: suspend (Double, Double) -> String? = { lat, lng -> PlaceGeocoder.label(context, lat, lng) },
    ): ClosedStay? = lock.withLock {
        val prefs = prefs(context)
        if (!enabled) {
            if (readCandidate(prefs) != null) prefs.edit { putCandidate(null) }
            return@withLock null
        }
        val step = PlaceClustering.step(readCandidate(prefs), fix)
        val closed = step.closed
        if (closed != null) {
            try {
                recordStay(dao, closed, zone, geocode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "place visit write failed", e)
            }
        }
        prefs.edit { putCandidate(step.candidate) }
        closed
    }

    private suspend fun recordStay(
        dao: PhoneLogDao,
        stay: ClosedStay,
        zone: ZoneId,
        geocode: suspend (Double, Double) -> String?,
    ) {
        val key0 = PlaceClustering.placeKey(stay.lat, stay.lng)
        val place = PlaceClustering.nearestPlace(dao.allPlaces(), stay.lat, stay.lng) ?: dao.getPlace(key0)
        val key = place?.placeKey ?: key0
        val label = PlaceClustering.chooseLabel(place, stay.lat, stay.lng, geocode)
        val base = place ?: KnownPlaceEntity(placeKey = key, lat = stay.lat, lng = stay.lng)
        dao.upsertPlace(
            base.copy(
                label = if (label.persist) label.text else base.label,
                visits = base.visits + 1,
                lastSeenAt = maxOf(base.lastSeenAt ?: 0L, stay.leftAt),
            ),
        )
        for (part in PlaceClustering.splitByDay(stay.arrivedAt, stay.leftAt, zone)) {
            dao.insertVisit(
                PlaceVisitEntity(
                    day = part.day,
                    placeKey = key,
                    label = label.text,
                    arrivedAt = part.startMs,
                    leftAt = part.endMs,
                    source = SOURCE_FUSED,
                ),
            )
        }
    }

    /** The owner names a place; its logged visits take the name too. False for a blank name or an unknown key. */
    suspend fun renamePlace(dao: PhoneLogDao, key: String, label: String): Boolean {
        val name = label.trim().take(MAX_LABEL)
        if (name.isEmpty()) return false
        val place = dao.getPlace(key) ?: return false
        dao.upsertPlace(place.copy(label = name, namedByOwner = true))
        dao.relabelVisits(key, name)
        return true
    }

    /** The owner forgets a place: the place and every visit to it are deleted. */
    suspend fun forgetPlace(dao: PhoneLogDao, key: String) {
        dao.deleteVisitsForPlace(key)
        dao.deletePlace(key)
    }

    /** Location (fine or coarse) and, on Android 10+, "Allow all the time". */
    fun hasPermissions(context: Context): Boolean {
        val foreground = PermissionHelper.hasRuntime(context, listOf(Manifest.permission.ACCESS_FINE_LOCATION)) ||
            PermissionHelper.hasRuntime(context, listOf(Manifest.permission.ACCESS_COARSE_LOCATION))
        if (!foreground) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return PermissionHelper.hasRuntime(context, listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
        }
        return true
    }

    fun isRunning(context: Context): Boolean = prefs(context).getLong(KEY_RUNNING_SINCE, 0L) > 0L

    /** Minutes of [dayStart, dayEnd) the tracker was running (for the places coverage channel). */
    fun runningMinutes(context: Context, dayStart: Long, dayEnd: Long, nowMs: Long): Int {
        val prefs = prefs(context)
        val since = prefs.getLong(KEY_RUNNING_SINCE, 0L).takeIf { it > 0L }
        return trackedMinutes(readSegments(prefs), since, dayStart, dayEnd, nowMs)
    }

    /** Pure: the minutes of [dayStart, min(dayEnd, nowMs)) covered by the on/off segments plus an open one. */
    internal fun trackedMinutes(
        segments: List<Pair<Long, Long>>,
        openSince: Long?,
        dayStart: Long,
        dayEnd: Long,
        nowMs: Long,
    ): Int {
        val end = minOf(dayEnd, nowMs)
        if (end <= dayStart) return 0
        val all = segments + listOfNotNull(openSince?.let { it to nowMs })
        var covered = 0L
        var reach = dayStart
        for ((from, to) in all.sortedBy { it.first }) {
            val s = maxOf(from, reach)
            val e = minOf(to, end)
            if (e > s) {
                covered += e - s
                reach = e
            }
        }
        return (covered / 60_000L).toInt()
    }

    /** The stay in progress when it has lasted [PlaceClustering.MIN_STAY_MS] by [nowMs] (no departure fix yet). */
    internal fun ongoingStay(context: Context, nowMs: Long): PlaceCandidate? {
        val prefs = prefs(context)
        if (prefs.getLong(KEY_RUNNING_SINCE, 0L) <= 0L) return null
        val candidate = readCandidate(prefs) ?: return null
        return candidate.takeIf { nowMs - it.firstAt >= PlaceClustering.MIN_STAY_MS }
    }

    internal fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun readCandidate(prefs: SharedPreferences): PlaceCandidate? {
        val fixes = prefs.getInt(KEY_FIXES, 0)
        if (fixes <= 0) return null
        return PlaceCandidate(
            lat = Double.fromBits(prefs.getLong(KEY_LAT, 0L)),
            lng = Double.fromBits(prefs.getLong(KEY_LNG, 0L)),
            firstAt = prefs.getLong(KEY_FIRST, 0L),
            lastAt = prefs.getLong(KEY_LAST, 0L),
            fixes = fixes,
        )
    }

    private fun SharedPreferences.Editor.putCandidate(candidate: PlaceCandidate?) {
        if (candidate == null) {
            remove(KEY_LAT)
            remove(KEY_LNG)
            remove(KEY_FIRST)
            remove(KEY_LAST)
            remove(KEY_FIXES)
            return
        }
        putLong(KEY_LAT, candidate.lat.toRawBits())
        putLong(KEY_LNG, candidate.lng.toRawBits())
        putLong(KEY_FIRST, candidate.firstAt)
        putLong(KEY_LAST, candidate.lastAt)
        putInt(KEY_FIXES, candidate.fixes)
    }

    internal fun markStarted(context: Context, nowMs: Long) {
        val prefs = prefs(context)
        if (prefs.getLong(KEY_RUNNING_SINCE, 0L) > 0L) return
        prefs.edit { putLong(KEY_RUNNING_SINCE, nowMs) }
    }

    internal fun markStopped(context: Context, nowMs: Long) {
        val prefs = prefs(context)
        val since = prefs.getLong(KEY_RUNNING_SINCE, 0L)
        val segments = readSegments(prefs).toMutableList()
        if (since > 0L && nowMs > since) segments += since to nowMs
        val kept = segments.filter { it.second >= nowMs - SEGMENT_KEEP_MS }.takeLast(MAX_SEGMENTS)
        prefs.edit {
            remove(KEY_RUNNING_SINCE)
            putString(KEY_SEGMENTS, kept.joinToString(";") { "${it.first}:${it.second}" })
            putCandidate(null)
        }
    }

    private fun readSegments(prefs: SharedPreferences): List<Pair<Long, Long>> =
        prefs.getString(KEY_SEGMENTS, null).orEmpty()
            .split(';')
            .mapNotNull { part ->
                val bits = part.split(':')
                val from = bits.getOrNull(0)?.toLongOrNull()
                val to = bits.getOrNull(1)?.toLongOrNull()
                if (from != null && to != null && to > from) from to to else null
            }

    private fun fixIntent(context: Context): PendingIntent =
        // MUTABLE: Play Services adds the LocationResult to this intent.
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, PlaceFixReceiver::class.java).setAction(ACTION_FIX),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )

    private fun existingFixIntent(context: Context): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, PlaceFixReceiver::class.java).setAction(ACTION_FIX),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_MUTABLE,
        )
}

/** Read side of the places log for the scorer and the UI. */
object PlaceVisits {
    /** The visits logged for [day]. */
    suspend fun visitsOn(dao: PhoneLogDao, day: LocalDate): List<PlaceVisitEntity> = dao.visitsForDay(day.toString())

    /**
     * The logged visits plus the stay in progress: he has been at the candidate since its first
     * fix and no departure fix came yet (the tracker hears nothing while he sits still). Used for
     * a day that ended while he was still there (home overnight). The extra row is not stored;
     * its leftAt is null while the stay is still open on [day].
     */
    suspend fun visitsOn(
        context: Context,
        dao: PhoneLogDao,
        day: LocalDate,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<PlaceVisitEntity> {
        val stored = visitsOn(dao, day)
        val ongoing = PlaceVisitTracker.ongoingStay(context, nowMs) ?: return stored
        val dayEnd = PhoneDays.endMs(day, zone)
        val start = maxOf(ongoing.firstAt, PhoneDays.startMs(day, zone))
        val end = minOf(nowMs, dayEnd)
        if (end <= start) return stored
        val place = PlaceClustering.nearestPlace(dao.allPlaces(), ongoing.lat, ongoing.lng)
        val row = PlaceVisitEntity(
            day = day.toString(),
            placeKey = place?.placeKey ?: PlaceClustering.placeKey(ongoing.lat, ongoing.lng),
            label = place?.let { labelOf(it) } ?: PlaceClustering.fallbackLabel(ongoing.lat, ongoing.lng),
            arrivedAt = start,
            leftAt = if (nowMs < dayEnd) null else end,
            source = PlaceVisitTracker.SOURCE_FUSED,
        )
        return (stored + row).sortedBy { it.arrivedAt }
    }

    /** A known place's display name: its label, or "Place near <lat>,<lng>". */
    fun labelOf(place: KnownPlaceEntity): String =
        place.label?.trim()?.takeIf { it.isNotEmpty() } ?: PlaceClustering.fallbackLabel(place.lat, place.lng)
}

/** On-device reverse geocoding for a place label ("street, district"). Null when unavailable. */
internal object PlaceGeocoder {
    private const val TIMEOUT_MS = 5_000L

    suspend fun label(context: Context, lat: Double, lng: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        val address = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    firstAddress(geocoder, lat, lng)
                } else {
                    firstAddressBlocking(geocoder, lat, lng)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "reverse geocode failed", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "reverse geocode rejected the fix", e)
            null
        }
        return address?.let { PlaceClustering.addressLabel(it.thoroughfare, it.subLocality, it.locality) }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun firstAddress(geocoder: Geocoder, lat: Double, lng: Double): Address? =
        suspendCancellableCoroutine { cont ->
            geocoder.getFromLocation(lat, lng, 1, object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: MutableList<Address>) {
                    if (cont.isActive) cont.resume(addresses.firstOrNull())
                }

                override fun onError(errorMessage: String?) {
                    Log.w(TAG, "reverse geocode error: $errorMessage")
                    if (cont.isActive) cont.resume(null)
                }
            })
        }

    @Suppress("DEPRECATION")
    private suspend fun firstAddressBlocking(geocoder: Geocoder, lat: Double, lng: Double): Address? =
        withContext(Dispatchers.IO) { geocoder.getFromLocation(lat, lng, 1)?.firstOrNull() }
}

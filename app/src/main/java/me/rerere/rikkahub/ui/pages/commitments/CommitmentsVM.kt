package me.rerere.rikkahub.ui.pages.commitments

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.commitments.CUE_VALUE_MAX_CHARS
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.commitments.CueTargets
import me.rerere.rikkahub.data.commitments.LaunchableApp
import me.rerere.rikkahub.data.commitments.topicKeywords
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.intentions.Intentions
import me.rerere.rikkahub.data.intentions.spec
import me.rerere.rikkahub.data.intentions.unavailable
import me.rerere.rikkahub.data.phone.PlaceVisits

private const val TAG = "CommitmentsVM"

/** How a due date reads: "Overdue · 3 Mar", "Due today", "Tomorrow", or the day itself. */
enum class DueWhen { OVERDUE, TODAY, TOMORROW, LATER }

fun dueWhen(date: LocalDate, today: LocalDate): DueWhen = when {
    date < today -> DueWhen.OVERDUE
    date == today -> DueWhen.TODAY
    date == today.plusDays(1) -> DueWhen.TOMORROW
    else -> DueWhen.LATER
}

/** Memory plan 3.3 - one commitment's cue as the page shows it. */
/** [unavailable]: armed, but the phone can't watch for it now (no accessibility for an app cue, no background location for a place). */
data class CommitmentCue(val state: String, val spec: CueSpec, val unavailable: Boolean = false)

/**
 * A launcher icon drawn at [sizePx] square, or null when the package is gone or has no drawable
 * icon (the chip keeps its phone glyph). Blocking: call it off the main thread.
 */
internal fun appIconBitmap(pm: PackageManager, pkg: String, sizePx: Int = APP_ICON_PX): ImageBitmap? = try {
    pm.getApplicationIcon(pkg).toBitmap(sizePx, sizePx).asImageBitmap()
} catch (e: PackageManager.NameNotFoundException) {
    Log.i(TAG, "no icon for $pkg: not installed", e)
    null
} catch (e: RuntimeException) {
    Log.w(TAG, "icon for $pkg not drawn", e)
    null
}

/** Big enough for the 24dp picker row at xxxhdpi, small enough that 40 icons stay under 1.5 MB. */
private const val APP_ICON_PX = 96

/** SOTA plan 2.3 - backs the commitments page: the ledger flow plus the row actions. */
class CommitmentsVM(
    private val store: CommitmentStore,
    private val settingsStore: SettingsStore,
    /** Memory plan 3.3 - arms a draft cue and counts the row he opens as a look at its cue. */
    private val intentions: Intentions,
    /** The apps and known places the "When…" picker offers. */
    private val cueTargets: CueTargets,
) : ViewModel(), KoinComponent {

    init {
        // Opening the ledger also returns elapsed snoozes to open. Opening the page is not a look
        // at every cue it lists: only the row whose menu he opens counts ([lookedAt]).
        viewModelScope.launch {
            store.reopenDueSnoozes()
        }
    }

    // Seed null, not emptyList(): an empty seed is
    // indistinguishable from "the store has nothing", so the page painted "No commitments
    // yet" for the frames before the first Room emission. Favorites/History/Entities already
    // gate on null; this screen and Research History were the two that regressed.
    val state: StateFlow<List<CommitmentEntity>?> = store.allFlow
        .map<List<CommitmentEntity>, List<CommitmentEntity>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Phase 8 - the nudge toggle, surfaced in the page header row. */
    val nudgesEnabled = settingsStore.settingsFlow
        .map { it.commitmentNudgesEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setNudgesEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(commitmentNudgesEnabled = enabled) } }
    }

    /** The extraction toggle, decoupled from the memory master. */
    val extractionEnabled = settingsStore.settingsFlow
        .map { it.commitmentExtractionEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun setExtractionEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(commitmentExtractionEnabled = enabled) } }
    }

    fun markDone(id: String) = launchOp { store.setStatus(id, CommitmentStatus.DONE) }
    fun reopen(id: String) = launchOp { store.setStatus(id, CommitmentStatus.OPEN) }
    fun drop(id: String) = launchOp { store.setStatus(id, CommitmentStatus.DROPPED) }
    fun delete(id: String) = launchOp { store.delete(id) }
    fun snoozeTomorrow(id: String) = launchOp { store.snooze(id, dueMs(daysFromNow = 1)) }

    fun add(text: String, dueAt: Long?, cue: CueSpec? = null) = launchOp {
        if (text.isBlank()) return@launchOp
        val id = store.add(text = text, dueAt = dueAt)
        // A cue he picked himself is armed at once.
        if (cue != null) store.attachCue(id, cue, CueOrigins.EXPLICIT, armed = true)
    }

    /**
     * Memory plan 3.3 - each commitment's cue and its state, by commitment id. Every cue write goes
     * through [Intentions], whose flow re-reads the rows; the ledger flow covers closes and deletes.
     */
    val cues: StateFlow<Map<String, CommitmentCue>> = combine(store.allFlow, intentions.cuesFlow) { _, rows ->
        rows.mapNotNull { row -> row.spec()?.let { spec -> row.commitmentId to CommitmentCue(row.state, spec, row.unavailable) } }.toMap()
    }
        .catch { e ->
            Log.w(TAG, "cues not read", e)
            emit(emptyMap())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** An implicit cue waits as a draft until he taps Arm. */
    fun arm(id: String) = launchOp {
        try {
            intentions.arm(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cue for $id not armed", e)
        }
    }

    private val _apps = MutableStateFlow<List<LaunchableApp>?>(null)

    /** The apps the picker offers; null until [loadCueTargets] has read them. */
    val apps: StateFlow<List<LaunchableApp>?> = _apps.asStateFlow()

    private val _places = MutableStateFlow<List<KnownPlaceEntity>>(emptyList())

    /** The known places the picker offers, most visited first. */
    val places: StateFlow<List<KnownPlaceEntity>> = _places.asStateFlow()

    /** The "When…" picker opened: read the apps and places once per page. */
    fun loadCueTargets() {
        if (_apps.value != null) return
        viewModelScope.launch {
            _places.value = cueTargets.places()
            _apps.value = cueTargets.apps()
        }
    }

    private val _appIcons = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())

    /** Real launcher icons by package, for app cue chips and the picker; filled in by [loadAppIcons]. */
    val appIcons: StateFlow<Map<String, ImageBitmap>> = _appIcons.asStateFlow()

    /** Packages already asked for (main thread only), so a recomposition never reads an icon twice. */
    private val iconsAsked = HashSet<String>()

    /** Reads each package's icon once, off the main thread; one that can't be read keeps the phone glyph. */
    fun loadAppIcons(packages: Collection<String>) {
        val wanted = packages.filter { it.isNotBlank() && iconsAsked.add(it) }
        if (wanted.isEmpty()) return
        viewModelScope.launch {
            val loaded: Map<String, ImageBitmap> = withContext(Dispatchers.IO) {
                val pm = packageManagerOrNull() ?: return@withContext emptyMap<String, ImageBitmap>()
                wanted.mapNotNull { pkg -> appIconBitmap(pm, pkg)?.let { pkg to it } }.toMap()
            }
            if (loaded.isNotEmpty()) _appIcons.update { it + loaded }
        }
    }

    private fun packageManagerOrNull(): PackageManager? = try {
        get<Context>().packageManager
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "no package manager for app icons", e)
        null
    }

    /** He opened this row's menu: one look at its cue (the likely-forgotten clock); a failure is logged. */
    fun lookedAt(id: String) = launchOp {
        try {
            intentions.noteExposure(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cue exposure for $id not noted", e)
        }
    }

    private fun launchOp(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    companion object {
        /** The minutes-before choices for a calendar cue. */
        val CALENDAR_MINUTES = listOf(5, 15, 30, 60)

        /** The "When…" picker's choice as a cue; null while it is incomplete. */
        fun pickedCue(
            type: String,
            text: String,
            app: LaunchableApp?,
            place: KnownPlaceEntity?,
            minutesBefore: Int,
        ): CueSpec? {
            val value = text.trim().take(CUE_VALUE_MAX_CHARS)
            return when (type) {
                CueTypes.PERSON -> value.takeIf { it.isNotEmpty() }?.let { CueSpec(type = CueTypes.PERSON, person = it) }
                CueTypes.APP -> app?.let { CueSpec(type = CueTypes.APP, pkg = it.pkg, appLabel = it.label) }
                CueTypes.PLACE -> place?.let {
                    CueSpec(type = CueTypes.PLACE, placeKey = it.placeKey, placeLabel = PlaceVisits.labelOf(it))
                }
                CueTypes.WIFI_CHARGING -> CueSpec(type = CueTypes.WIFI_CHARGING)
                CueTypes.CALENDAR -> value.takeIf { it.isNotEmpty() }?.let {
                    CueSpec(type = CueTypes.CALENDAR, titleContains = it, minutesBefore = minutesBefore)
                }
                CueTypes.TOPIC -> topicKeywords(value).takeIf { it.isNotEmpty() }?.let {
                    CueSpec(type = CueTypes.TOPIC, keywords = it)
                }
                else -> null
            }
        }

        /** The live commitment due soonest (open or snoozed, with a date), for the home-screen widget. */
        fun nextDue(rows: List<CommitmentEntity>): CommitmentEntity? = rows
            .filter { (it.status == CommitmentStatus.OPEN || it.status == CommitmentStatus.SNOOZED) && it.dueAt != null }
            .minByOrNull { it.dueAt ?: Long.MAX_VALUE }

        /** 09:00 local, N days out - the friendly default time for chips. */
        fun dueMs(daysFromNow: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
            LocalDate.now(zone)
                .plusDays(daysFromNow)
                .atTime(LocalTime.of(9, 0))
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
    }
}

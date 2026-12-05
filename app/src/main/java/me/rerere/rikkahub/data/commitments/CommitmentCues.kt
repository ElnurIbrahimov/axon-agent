package me.rerere.rikkahub.data.commitments

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueTypes

private const val TAG = "CommitmentCues"

/** Most keywords one topic cue keeps. */
private const val TOPIC_MAX_KEYWORDS = 6

/** Words too common to be a topic on their own (EN/RU/AZ, folded). */
private val TOPIC_STOP_WORDS = setOf(
    "the", "and", "about", "for", "with", "that", "this",
    "про", "это", "что", "для", "как",
    "ile", "haqqinda", "barede",
)

private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
private val TOPIC_SPLIT = Regex("[,;\\s]+")

/** An app he can open from the launcher: its label and package. */
data class LaunchableApp(val label: String, val pkg: String)

/**
 * Memory plan 3.3 - what a cue can point at: the apps he can open and the places Axon knows.
 * Both lookups are best effort: a failure is logged and reads as none, and the cue keeps the
 * name he used.
 */
class CueTargets(
    /** The launcher apps ([launchableApps] in the app); called off the main thread. */
    private val launchable: () -> List<LaunchableApp>,
    private val phoneLogDao: PhoneLogDao?,
) {
    suspend fun apps(): List<LaunchableApp> = try {
        withContext(Dispatchers.IO) { launchable() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "launchable apps not read", e)
        emptyList()
    }

    /** The known places, most visited first; one without a name is never matched by name. */
    suspend fun places(): List<KnownPlaceEntity> = try {
        phoneLogDao?.allPlaces().orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "known places not read", e)
        emptyList()
    }

    /** The stored cue for an extracted or agent-given one; only app and place cues read the lookups. */
    suspend fun specOf(draft: CueDraft): CueSpec? = cueSpecOf(
        draft = draft,
        apps = if (draft.type == CueTypes.APP) apps() else emptyList(),
        places = if (draft.type == CueTypes.PLACE) places() else emptyList(),
    )
}

/** The apps with a launcher entry, by label; Axon itself is left out. Blocking: call it off the main thread. */
fun launchableApps(context: Context): List<LaunchableApp> {
    val pm = context.packageManager
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    val resolved = pm.queryIntentActivities(launcher, 0)
    return resolved.mapNotNull { info ->
        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
        if (pkg == context.packageName) return@mapNotNull null
        val label = info.loadLabel(pm).toString().trim()
        if (label.isEmpty()) null else LaunchableApp(label, pkg)
    }
        .distinctBy { it.pkg }
        .sortedBy { foldForMatch(it.label) }
}

/**
 * The stored spec for a cue draft. An app name is matched to an installed app (exact name first,
 * then a single name that shares all its words); a place name to a known place the same way.
 * No match keeps the name he used (appLabel / placeLabel) so the chip still reads right.
 */
internal fun cueSpecOf(
    draft: CueDraft,
    apps: List<LaunchableApp>,
    places: List<KnownPlaceEntity>,
): CueSpec? {
    val value = draft.value.trim()
    return when (draft.type) {
        CueTypes.PERSON -> value.takeIf { it.isNotEmpty() }?.let { CueSpec(type = CueTypes.PERSON, person = it) }
        CueTypes.APP -> value.takeIf { it.isNotEmpty() }?.let { name ->
            val app = bestNameMatch(name, apps) { it.label }
            CueSpec(type = CueTypes.APP, pkg = app?.pkg, appLabel = app?.label ?: name)
        }
        CueTypes.PLACE -> value.takeIf { it.isNotEmpty() }?.let { name ->
            val place = bestNameMatch(name, places) { it.label.orEmpty() }
            CueSpec(type = CueTypes.PLACE, placeKey = place?.placeKey, placeLabel = place?.label?.trim() ?: name)
        }
        CueTypes.CALENDAR -> value.takeIf { it.isNotEmpty() }?.let { CueSpec(type = CueTypes.CALENDAR, titleContains = it) }
        CueTypes.TOPIC -> topicKeywords(value).takeIf { it.isNotEmpty() }?.let { CueSpec(type = CueTypes.TOPIC, keywords = it) }
        CueTypes.WIFI_CHARGING -> CueSpec(type = CueTypes.WIFI_CHARGING)
        else -> null
    }
}

/** Words of a name, folded ("İş yeri" and "is yeri" read alike), punctuation dropped. */
private fun nameWords(text: String): List<String> =
    foldForMatch(text).split(NON_WORD).filter { it.isNotEmpty() }

/**
 * The candidate whose name equals [name] once folded; otherwise the one candidate whose words
 * contain all of the name's, or the other way round ("the office" -> "Office"). Two partial
 * matches are a guess, so neither is taken.
 */
internal fun <T> bestNameMatch(name: String, candidates: List<T>, nameOf: (T) -> String): T? {
    val words = nameWords(name)
    if (words.isEmpty()) return null
    candidates.firstOrNull { nameWords(nameOf(it)) == words }?.let { return it }
    val wanted = words.toSet()
    return candidates.filter { candidate ->
        val other = nameWords(nameOf(candidate)).toSet()
        other.isNotEmpty() && (wanted.containsAll(other) || other.containsAll(wanted))
    }.singleOrNull()
}

/**
 * Topic keywords: split on commas and spaces, folded, filler words and words under three letters
 * dropped (a short one with a digit stays: "Q4"), at most six.
 */
internal fun topicKeywords(text: String): List<String> =
    text.split(TOPIC_SPLIT)
        .map { foldForMatch(it.trim()).trim('.', '!', '?', ':', '"', '\'') }
        .filter { (it.length >= 3 || (it.length == 2 && it.any(Char::isDigit))) && it !in TOPIC_STOP_WORDS }
        .distinct()
        .take(TOPIC_MAX_KEYWORDS)

/** The cue's value in his words: the person, app, place, event words or keywords; empty for Wi-Fi + charging. */
internal fun cueValueText(spec: CueSpec): String = when (spec.type) {
    CueTypes.PERSON -> spec.person.orEmpty()
    CueTypes.APP -> spec.appLabel ?: spec.pkg.orEmpty()
    CueTypes.PLACE -> spec.placeLabel ?: spec.placeKey.orEmpty()
    CueTypes.CALENDAR -> spec.titleContains.orEmpty()
    CueTypes.TOPIC -> spec.keywords.joinToString(", ")
    else -> ""
}

package me.rerere.rikkahub.data.ai.memory.probes

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.PhoneRecords

/**
 * Plan 1.6 - a check code can run against what really happened, to test one of Axon's beliefs.
 * [check] looks at [window] (epoch ms) and answers with a [ProbeResult]; it never asks a model.
 */
interface EvidenceProbe {
    val type: String
    suspend fun check(params: JsonObject, window: LongRange): ProbeResult
}

/**
 * A probe's answer: [outcome] true (the belief held), false (it did not) or null (no answer yet).
 * [coverage] says how much of the window the probe could see: 0.0 when a permission is missing
 * ("I wasn't watching"), 1.0 when it saw it all.
 */
data class ProbeResult(val outcome: Boolean?, val note: String, val coverage: Double) {
    companion object {
        fun notWatching(note: String) = ProbeResult(null, note, 0.0)
    }
}

/** The fixed probe list (plan section 2). No model ever invents a probe type. */
object ProbeTypes {
    const val CHAT_TOPIC = "chat_topic"
    const val COMMITMENT_DONE = "commitment_done"
    const val CALENDAR_KEPT = "calendar_kept"
    const val CALL_WITH = "call_with"
    const val SMS_WITH = "sms_with"

    /** Not a probe: a question for the owner ("Check this"). */
    const val ASK = "ask"

    val PROBES = listOf(CHAT_TOPIC, COMMITMENT_DONE, CALENDAR_KEPT, CALL_WITH, SMS_WITH)

    // Plan section 2, Surprise Loop - probes over his day: when he writes, in which language,
    // whether he keeps Axon's first reply, and the two day logs (app usage, place visits).
    const val FIRST_CHAT_BEFORE = "first_chat_before"
    const val LANGUAGE_USED = "language_used"
    const val KEEPS_FIRST_REPLY = "keeps_first_reply"
    const val APP_OPENED = "app_opened"
    const val APP_MINUTES = "app_minutes"
    const val VISITED = "visited"
    const val AT_PLACE_BY = "at_place_by"

    /**
     * Probes that look for something happening (a mention, a call, an SMS, an app opened, a
     * visit). Not seeing it is no evidence: he may simply not have talked about it that week.
     */
    val PRESENCE = setOf(CHAT_TOPIC, CALL_WITH, SMS_WITH, APP_OPENED, VISITED)

    /** Every probe a forecast may use: the re-test probes and the day probes. */
    val FORECAST_PROBES = PROBES + listOf(
        FIRST_CHAT_BEFORE, LANGUAGE_USED, KEEPS_FIRST_REPLY, APP_OPENED, APP_MINUTES, VISITED, AT_PLACE_BY,
    )

    /** "in", "out" or "any" for the call / SMS probes. */
    val DIRECTIONS = setOf(PhoneRecords.IN, PhoneRecords.OUT, "any")

    /** The languages [LANGUAGE_USED] tells apart (see [messageLanguage]). */
    val LANGUAGES = setOf("en", "ru", "az")
}

/**
 * The observation_coverage channel each probe reads from (the CoverageCompiler's names). Chat is
 * always watched: commitments live in the app, so they count as chat.
 */
object ProbeChannels {
    const val CHAT = "chat"
    const val CALLS = "calls"
    const val SMS = "sms"
    const val CALENDAR = "calendar"
    const val USAGE = "usage"
    const val PLACES = "places"

    fun of(type: String): String = when (type) {
        ProbeTypes.CALL_WITH -> CALLS
        ProbeTypes.SMS_WITH -> SMS
        ProbeTypes.CALENDAR_KEPT -> CALENDAR
        ProbeTypes.APP_OPENED, ProbeTypes.APP_MINUTES -> USAGE
        ProbeTypes.VISITED, ProbeTypes.AT_PLACE_BY -> PLACES
        else -> CHAT
    }
}

/**
 * The owner wrote about one of [keywords] in his own chats in the window. Matching folds case and
 * accents ("Bakı", "bakı", "Baki"); a keyword of four letters or more also matches with an ending
 * ("Bakıda", "Bakıya"), a shorter one only as a whole word. Chat is always watched (coverage 1).
 */
class ChatTopicProbe(private val ownerMessages: suspend (LongRange) -> List<String>) : EvidenceProbe {
    override val type = ProbeTypes.CHAT_TOPIC

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val keywords = stringList(params, "keywords")
        if (keywords.isEmpty()) return ProbeResult.notWatching("no keywords to look for")
        val folded = keywords.map { foldForMatch(it).trim() }.filter { it.isNotEmpty() }
        for (message in ownerMessages(window)) {
            val text = foldForMatch(message)
            val hit = folded.firstOrNull { mentions(text, it) }
            if (hit != null) return ProbeResult(true, "chat mentioned \"$hit\"", 1.0)
        }
        return ProbeResult(false, "no chat about ${keywords.joinToString(", ") { "\"$it\"" }}", 1.0)
    }

    companion object {
        /** [keyword] starts a word of [text] (both folded); a short keyword must be the whole word. */
        fun mentions(text: String, keyword: String): Boolean {
            if (keyword.isEmpty()) return false
            var from = 0
            while (true) {
                val at = text.indexOf(keyword, from)
                if (at < 0) return false
                val startsWord = at == 0 || !text[at - 1].isLetterOrDigit()
                val end = at + keyword.length
                val endsWord = end >= text.length || !text[end].isLetterOrDigit()
                if (startsWord && (endsWord || keyword.length >= INFLECTED_MIN)) return true
                from = at + 1
            }
        }

        private const val INFLECTED_MIN = 4
    }
}

/** The commitment [id] was marked done (true), dropped or left open past its day (false). */
class CommitmentDoneProbe(private val dao: CommitmentDao) : EvidenceProbe {
    override val type = ProbeTypes.COMMITMENT_DONE

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val id = string(params, "id") ?: return ProbeResult.notWatching("no commitment id")
        val row = dao.activeOnce().firstOrNull { it.id == id }
            ?: dao.closedSince(0L).firstOrNull { it.id == id }
            ?: return ProbeResult.notWatching("the commitment is gone")
        return when (row.status) {
            CommitmentStatus.DONE -> ProbeResult(true, "marked done", 1.0)
            CommitmentStatus.DROPPED -> ProbeResult(false, "dropped", 1.0)
            else -> {
                val due = row.dueAt
                if (due != null && due < window.last) {
                    ProbeResult(false, "still open after its day", 1.0)
                } else {
                    ProbeResult(null, "still open", 1.0)
                }
            }
        }
    }
}

/** The calendar event [title] around [begin_ms] is still on the calendar, not cancelled, once its time came. */
class CalendarKeptProbe(private val phone: PhoneRecordSource) : EvidenceProbe {
    override val type = ProbeTypes.CALENDAR_KEPT

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val title = string(params, "title") ?: return ProbeResult.notWatching("no event title")
        val begin = long(params, "begin_ms") ?: return ProbeResult.notWatching("no event time")
        val events = phone.calendarBetween(begin - DAY_MS, begin + DAY_MS, PhoneRecords.MAX_ROWS)
            ?: return ProbeResult.notWatching("no calendar permission")
        if (begin > window.last) return ProbeResult(null, "not yet", 1.0)
        val wanted = foldForMatch(title).trim()
        val hit = events.firstOrNull { event ->
            val have = foldForMatch(event.title).trim()
            have.isNotEmpty() && (have.contains(wanted) || wanted.contains(have))
        }
        return when {
            hit == null -> ProbeResult(false, "\"$title\" is not on the calendar", 1.0)
            hit.canceled -> ProbeResult(false, "\"$title\" was cancelled", 1.0)
            else -> ProbeResult(true, "\"$title\" kept", 1.0)
        }
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}

/** A call with [contact] in direction [dir] ("in", "out" or "any") happened in the window. */
class CallWithProbe(private val phone: PhoneRecordSource) : EvidenceProbe {
    override val type = ProbeTypes.CALL_WITH

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val contact = string(params, "contact") ?: return ProbeResult.notWatching("no contact")
        val dir = string(params, "dir") ?: "any"
        val calls = phone.callsBetween(window.first, window.last, PhoneRecords.MAX_ROWS)
            ?: return ProbeResult.notWatching("no call-log permission")
        val hit = calls.any { PhoneRecords.contactMatches(contact, it.name, it.number) && (dir == "any" || it.direction == dir) }
        return ProbeResult(hit, if (hit) "a call with $contact" else "no call with $contact", 1.0)
    }
}

/** An SMS with [contact] in direction [dir] ("in", "out" or "any") happened in the window. */
class SmsWithProbe(private val phone: PhoneRecordSource) : EvidenceProbe {
    override val type = ProbeTypes.SMS_WITH

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val contact = string(params, "contact") ?: return ProbeResult.notWatching("no contact")
        val dir = string(params, "dir") ?: "any"
        val messages = phone.smsBetween(window.first, window.last, PhoneRecords.MAX_ROWS)
            ?: return ProbeResult.notWatching("no SMS permission")
        val hit = messages.any { PhoneRecords.contactMatches(contact, it.name, it.address) && (dir == "any" || it.direction == dir) }
        return ProbeResult(hit, if (hit) "an SMS with $contact" else "no SMS with $contact", 1.0)
    }
}

/**
 * His first message of the day reached Axon before [hour]:00 (the day runs 04:00 to 04:00, so an
 * hour before 4 is the next morning). Over several days: true when it held on at least half.
 */
class FirstChatBeforeProbe(
    private val ownerMessages: suspend (LongRange) -> List<OwnerMessage>,
    private val zone: ZoneId,
) : EvidenceProbe {
    override val type = ProbeTypes.FIRST_CHAT_BEFORE

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val hour = int(params, "hour")?.takeIf { it in 0..23 } ?: return ProbeResult.notWatching("no hour")
        val days = probeDays(window, zone)
        if (days.isEmpty()) return ProbeResult.notWatching("an empty window")
        var held = 0
        var note = ""
        for (day in days) {
            val first = ownerMessages(day.range).minOfOrNull { it.atMs }
            if (first != null && first < day.deadline(hour, zone)) held++
            note = if (first == null) "no chat that day" else "first chat at ${clockOf(first, zone)}"
        }
        return ProbeResult(mostDays(held, days.size), daysNote(note, held, days.size, "first chat before ${hourLabel(hour)}"), 1.0)
    }
}

/** He wrote to Axon in [lang] ("en", "ru" or "az", told apart by [messageLanguage]) in the window. */
class LanguageUsedProbe(private val ownerMessages: suspend (LongRange) -> List<OwnerMessage>) : EvidenceProbe {
    override val type = ProbeTypes.LANGUAGE_USED

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val lang = string(params, "lang")?.lowercase()?.takeIf { it in ProbeTypes.LANGUAGES }
            ?: return ProbeResult.notWatching("no language")
        val used = ownerMessages(window).mapNotNull { messageLanguage(it.text) }.toSortedSet()
        val hit = lang in used
        val note = when {
            hit -> "wrote in $lang"
            used.isEmpty() -> "no chat"
            else -> "no message in $lang (wrote in ${used.joinToString(", ")})"
        }
        return ProbeResult(hit, note, 1.0)
    }
}

/**
 * At least [min_share] of Axon's replies in the window were kept as first written: one version, so
 * no regenerate and no edit. No replies at all is no answer.
 */
class KeepsFirstReplyProbe(
    private val chats: suspend () -> List<Conversation>,
    private val zone: ZoneId,
) : EvidenceProbe {
    override val type = ProbeTypes.KEEPS_FIRST_REPLY

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val minShare = double(params, "min_share")?.takeIf { it > 0.0 && it <= 1.0 }
            ?: return ProbeResult.notWatching("no share")
        val versions = replyVersionsIn(chats(), window, zone)
        if (versions.isEmpty()) return ProbeResult(null, "no replies from Axon", 1.0)
        val kept = versions.count { it == 1 }
        return ProbeResult(kept.toDouble() / versions.size >= minShare, "kept the first reply in $kept of ${versions.size}", 1.0)
    }
}

/**
 * He opened the app [pkg] (app_usage_day, one row per calendar day). Coverage is the usage log's
 * own (observation_coverage), so a day the summary did not run is "I wasn't watching".
 */
class AppOpenedProbe(private val dao: PhoneLogDao, private val zone: ZoneId) : EvidenceProbe {
    override val type = ProbeTypes.APP_OPENED

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val pkg = string(params, "pkg") ?: return ProbeResult.notWatching("no app")
        val days = probeDays(window, zone)
        if (days.isEmpty()) return ProbeResult.notWatching("an empty window")
        val coverage = channelCoverage(dao, days.map { it.date }, ProbeChannels.USAGE)
        val opened = days.any { day ->
            dao.getUsage(day.date.toString(), pkg)?.let { it.launches > 0 || it.foregroundMs > 0 } == true
        }
        return ProbeResult(opened, if (opened) "$pkg opened" else "$pkg not opened", coverage)
    }
}

/** He spent at least [min] minutes in [pkg] (on at least half the days of a longer window). */
class AppMinutesProbe(private val dao: PhoneLogDao, private val zone: ZoneId) : EvidenceProbe {
    override val type = ProbeTypes.APP_MINUTES

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val pkg = string(params, "pkg") ?: return ProbeResult.notWatching("no app")
        val min = int(params, "min")?.takeIf { it in 1..MINUTES_PER_DAY } ?: return ProbeResult.notWatching("no minutes")
        val days = probeDays(window, zone)
        if (days.isEmpty()) return ProbeResult.notWatching("an empty window")
        val coverage = channelCoverage(dao, days.map { it.date }, ProbeChannels.USAGE)
        var held = 0
        var note = ""
        for (day in days) {
            val minutes = (dao.getUsage(day.date.toString(), pkg)?.foregroundMs ?: 0L) / MS_PER_MINUTE
            if (minutes >= min) held++
            note = "$pkg: $minutes min"
        }
        return ProbeResult(mostDays(held, days.size), daysNote(note, held, days.size, "$pkg $min+ min"), coverage)
    }
}

/**
 * He was at [place] (a place key, or a label folded like everywhere: "Bakı" is "bakı") in the
 * window. Visits only: [visitsOn] gives a day's visits (in the app, PlaceVisits.visitsOn with the
 * stay still in progress); coverage is the places log's own.
 */
class VisitedProbe(
    private val dao: PhoneLogDao,
    private val visitsOn: suspend (LocalDate) -> List<PlaceVisitEntity>,
    private val zone: ZoneId,
) : EvidenceProbe {
    override val type = ProbeTypes.VISITED

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val place = string(params, "place") ?: return ProbeResult.notWatching("no place")
        val days = probeDays(window, zone)
        if (days.isEmpty()) return ProbeResult.notWatching("an empty window")
        val coverage = channelCoverage(dao, days.map { it.date }, ProbeChannels.PLACES)
        val known = dao.allPlaces().associateBy { it.placeKey }
        val span = days.first().range.first..days.last().range.last
        val first = visitsIn(visitsOn, span, zone).filter { placeMatches(place, it, known) }.minByOrNull { it.arrivedAt }
        val note = if (first != null) "at $place from ${clockOf(maxOf(first.arrivedAt, span.first), zone)}" else "not at $place"
        return ProbeResult(first != null, note, coverage)
    }
}

/**
 * He was at [place] before [hour]:00 (on at least half the days of a longer window): a visit there
 * that started before the hour and had not ended before the day began.
 */
class AtPlaceByProbe(
    private val dao: PhoneLogDao,
    private val visitsOn: suspend (LocalDate) -> List<PlaceVisitEntity>,
    private val zone: ZoneId,
) : EvidenceProbe {
    override val type = ProbeTypes.AT_PLACE_BY

    override suspend fun check(params: JsonObject, window: LongRange): ProbeResult {
        val place = string(params, "place") ?: return ProbeResult.notWatching("no place")
        val hour = int(params, "hour")?.takeIf { it in 0..23 } ?: return ProbeResult.notWatching("no hour")
        val days = probeDays(window, zone)
        if (days.isEmpty()) return ProbeResult.notWatching("an empty window")
        val coverage = channelCoverage(dao, days.map { it.date }, ProbeChannels.PLACES)
        val known = dao.allPlaces().associateBy { it.placeKey }
        var held = 0
        var note = ""
        for (day in days) {
            val deadline = day.deadline(hour, zone)
            val first = visitsIn(visitsOn, day.range, zone)
                .filter { placeMatches(place, it, known) && it.arrivedAt < deadline }
                .minByOrNull { it.arrivedAt }
            if (first != null) held++
            note = if (first != null) {
                "at $place from ${clockOf(maxOf(first.arrivedAt, day.range.first), zone)}"
            } else {
                "not at $place before ${hourLabel(hour)}"
            }
        }
        return ProbeResult(mostDays(held, days.size), daysNote(note, held, days.size, "at $place before ${hourLabel(hour)}"), coverage)
    }
}

object EvidenceProbes {
    /** The probes the nightly re-tests run, by type. */
    fun standard(
        context: Context,
        commitments: CommitmentDao,
        ownerMessages: suspend (LongRange) -> List<String>,
        phone: PhoneRecordSource = PhoneRecords(context),
    ): Map<String, EvidenceProbe> = listOf(
        ChatTopicProbe(ownerMessages),
        CommitmentDoneProbe(commitments),
        CalendarKeptProbe(phone),
        CallWithProbe(phone),
        SmsWithProbe(phone),
    ).associateBy { it.type }

    /**
     * Every probe ([ProbeTypes.FORECAST_PROBES]), by type: the forecasts' checks. [ownChats] are his
     * recent chats; [placeVisits] a day's visits (PlaceVisits.visitsOn with the stay in progress).
     */
    fun all(
        commitments: CommitmentDao,
        phoneLog: PhoneLogDao,
        phone: PhoneRecordSource,
        ownChats: suspend () -> List<Conversation>,
        placeVisits: suspend (LocalDate) -> List<PlaceVisitEntity>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Map<String, EvidenceProbe> {
        val timed: suspend (LongRange) -> List<OwnerMessage> = { window -> ownerMessagesTimed(ownChats(), window, zone) }
        return listOf(
            ChatTopicProbe { window -> timed(window).map { it.text } },
            CommitmentDoneProbe(commitments),
            CalendarKeptProbe(phone),
            CallWithProbe(phone),
            SmsWithProbe(phone),
            FirstChatBeforeProbe(timed, zone),
            LanguageUsedProbe(timed),
            KeepsFirstReplyProbe(ownChats, zone),
            AppOpenedProbe(phoneLog, zone),
            AppMinutesProbe(phoneLog, zone),
            VisitedProbe(phoneLog, placeVisits, zone),
            AtPlaceByProbe(phoneLog, placeVisits, zone),
        ).associateBy { it.type }
    }
}

/** Telegram bridge chats ("[Telegram <id>]") may be someone else's words. */
private const val TELEGRAM_TITLE_PREFIX = "[Telegram"

/** Not incognito, and not a chat run on his behalf (scheduled jobs, sub-agents, automations, Telegram bridges). */
private fun isOwnersChat(conversation: Conversation): Boolean =
    !conversation.isEphemeral &&
        !me.rerere.rikkahub.service.AppOrigin.isMachineChatTitle(conversation.title) &&
        !conversation.title.startsWith(TELEGRAM_TITLE_PREFIX)

/**
 * What the owner himself wrote in [window]: user messages a person sent (no app-written driver
 * messages), outside incognito chats and chats run on his behalf (scheduled jobs, sub-agents,
 * external automations, Telegram bridges).
 */
fun ownerMessagesIn(
    conversations: List<Conversation>,
    window: LongRange,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): List<String> = conversations.asSequence()
    .filter(::isOwnersChat)
    .flatMap { it.currentMessages.asSequence() }
    .filter { it.role == MessageRole.USER && it.appOrigin == null }
    .filter { it.createdAt.toInstant(zone).toEpochMilliseconds() in window }
    .map { message -> message.parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text } }
    .filter { it.isNotBlank() }
    .toList()

/** One message the owner himself wrote, with its time (epoch ms). */
data class OwnerMessage(val atMs: Long, val text: String)

/** [ownerMessagesIn] with each message's time, for the probes that ask when he wrote. */
fun ownerMessagesTimed(
    conversations: List<Conversation>,
    window: LongRange,
    zone: ZoneId = ZoneId.systemDefault(),
): List<OwnerMessage> = conversations.asSequence()
    .filter(::isOwnersChat)
    .flatMap { it.currentMessages.asSequence() }
    .filter { it.role == MessageRole.USER && it.appOrigin == null }
    .map { message ->
        OwnerMessage(
            atMs = message.createdAt.toJavaLocalDateTime().atZone(zone).toInstant().toEpochMilli(),
            text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text },
        )
    }
    .filter { it.atMs in window && it.text.isNotBlank() }
    .toList()

/**
 * How many versions each of Axon's replies first written in [window] has, in his own one-to-one
 * chats (a room's replies are not his to keep). One version = kept as first written.
 */
internal fun replyVersionsIn(conversations: List<Conversation>, window: LongRange, zone: ZoneId): List<Int> =
    conversations.asSequence()
        .filter { isOwnersChat(it) && it.participants.isEmpty() }
        .flatMap { it.messageNodes.asSequence() }
        .mapNotNull { node ->
            val first = node.messages.firstOrNull()
            if (first == null || first.role != MessageRole.ASSISTANT) {
                null
            } else {
                val at = first.createdAt.toJavaLocalDateTime().atZone(zone).toInstant().toEpochMilli()
                if (at in window) node.messages.size else null
            }
        }
        .toList()

/** Azerbaijani letters a Latin message carries (Turkish shares some; they are read as AZ, not TR). */
private const val AZ_LETTERS = "əğıöüşçƏĞİÖÜŞÇ"

/**
 * The language of one message by its script: mostly Cyrillic is "ru"; Latin with an Azerbaijani
 * letter is "az"; other Latin is "en"; no letters at all is null.
 */
fun messageLanguage(text: String): String? {
    var cyrillic = 0
    var latin = 0
    var azLetter = false
    for (c in text) {
        when {
            c in AZ_LETTERS -> {
                azLetter = true
                latin++
            }
            c.code in 0x400..0x4FF -> cyrillic++
            c in 'a'..'z' || c in 'A'..'Z' || (c.code in 0xC0..0x24F && c.isLetter()) -> latin++
        }
    }
    return when {
        cyrillic == 0 && latin == 0 -> null
        cyrillic > latin -> "ru"
        azLetter -> "az"
        else -> "en"
    }
}

/** One 04:00-to-04:00 day of a probe window: its date and the part of the window it holds. */
data class ProbeDay(val date: LocalDate, val range: LongRange) {
    /** The first [hour]:00 of this day; an hour before [START_HOUR] falls on the next morning. */
    fun deadline(hour: Int, zone: ZoneId): Long =
        (if (hour >= START_HOUR) date else date.plusDays(1)).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    companion object {
        /** A probe day starts at 04:00 local, like the forecast window (plan section 2). */
        const val START_HOUR = 4
    }
}

/**
 * The days [window] covers, oldest first: each day whose noon falls inside it, with its part of
 * the window (04:00 to 04:00), at most the last [maxDays]. A window that holds no noon is one day,
 * the one it starts in, with the whole window.
 */
fun probeDays(window: LongRange, zone: ZoneId, maxDays: Int = MAX_PROBE_DAYS): List<ProbeDay> {
    if (window.isEmpty()) return emptyList()
    val lastDate = Instant.ofEpochMilli(window.last).atZone(zone).toLocalDate()
    var date = maxOf(Instant.ofEpochMilli(window.first).atZone(zone).toLocalDate(), lastDate.minusDays(maxDays.toLong()))
    val days = mutableListOf<ProbeDay>()
    while (!date.isAfter(lastDate)) {
        if (date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli() in window) {
            val start = date.atTime(ProbeDay.START_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
            val end = date.plusDays(1).atTime(ProbeDay.START_HOUR, 0).atZone(zone).toInstant().toEpochMilli() - 1
            days += ProbeDay(date, maxOf(window.first, start)..minOf(window.last, end))
        }
        date = date.plusDays(1)
    }
    if (days.isEmpty()) {
        val startDay = Instant.ofEpochMilli(window.first).atZone(zone).minusHours(ProbeDay.START_HOUR.toLong()).toLocalDate()
        return listOf(ProbeDay(startDay, window))
    }
    return days.takeLast(maxDays)
}

/**
 * The share of [dates] the [channel] log saw, from observation_coverage (covered minutes / 1440);
 * a day without a row saw nothing.
 */
suspend fun channelCoverage(dao: PhoneLogDao, dates: List<LocalDate>, channel: String): Double {
    if (dates.isEmpty()) return 0.0
    return dates.map { date ->
        val minutes = dao.coverageForDay(date.toString()).firstOrNull { it.channel == channel }?.coveredMinutes ?: 0
        minutes.coerceIn(0, MINUTES_PER_DAY).toDouble() / MINUTES_PER_DAY
    }.average()
}

/** The visits of the days around [range] that overlap it; a visit with no end yet is a stay still going on. */
internal suspend fun visitsIn(
    visitsOn: suspend (LocalDate) -> List<PlaceVisitEntity>,
    range: LongRange,
    zone: ZoneId,
): List<PlaceVisitEntity> {
    val last = Instant.ofEpochMilli(range.last).atZone(zone).toLocalDate()
    // A stay that began the evening before still counts; visits are filed under their arrival day.
    var date = maxOf(Instant.ofEpochMilli(range.first).atZone(zone).toLocalDate().minusDays(1), last.minusDays(MAX_PROBE_DAYS.toLong() + 1))
    val out = mutableListOf<PlaceVisitEntity>()
    while (!date.isAfter(last)) {
        out += visitsOn(date)
        date = date.plusDays(1)
    }
    return out.filter { it.arrivedAt <= range.last && (it.leftAt ?: Long.MAX_VALUE) >= range.first }
}

/** [visit] is the place [query] names: its key, or its label (or his name for it) folded, as a word. */
fun placeMatches(query: String, visit: PlaceVisitEntity, known: Map<String, KnownPlaceEntity>): Boolean {
    val wanted = foldForMatch(query).trim()
    if (wanted.isEmpty()) return false
    if (visit.placeKey == query.trim()) return true
    return listOfNotNull(visit.label, known[visit.placeKey]?.label).any { label ->
        val have = foldForMatch(label).trim()
        have == wanted || ChatTopicProbe.mentions(have, wanted)
    }
}

private const val MINUTES_PER_DAY = 24 * 60
private const val MS_PER_MINUTE = 60_000L
private const val MAX_PROBE_DAYS = 31

private fun mostDays(held: Int, days: Int): Boolean = days > 0 && held * 2 >= days

private fun daysNote(oneDay: String, held: Int, days: Int, what: String): String =
    if (days == 1) oneDay else "$what on $held of $days days"

private fun hourLabel(hour: Int): String = "${hour.toString().padStart(2, '0')}:00"

private fun clockOf(ms: Long, zone: ZoneId): String {
    val time = Instant.ofEpochMilli(ms).atZone(zone).toLocalTime()
    return "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
}

private fun string(params: JsonObject, key: String): String? =
    (params[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun long(params: JsonObject, key: String): Long? = (params[key] as? JsonPrimitive)?.longOrNull

private fun int(params: JsonObject, key: String): Int? = (params[key] as? JsonPrimitive)?.intOrNull

private fun double(params: JsonObject, key: String): Double? = (params[key] as? JsonPrimitive)?.doubleOrNull

private fun stringList(params: JsonObject, key: String): List<String> =
    (params[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }.orEmpty()

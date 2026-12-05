package me.rerere.rikkahub.data.commitments

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.intentions.CueTypes

/**
 * Memory plan 3.3 - the situation he tied a task to ("when Ilqar writes", "at the office"), as the
 * extractor or the agent named it. [value] is empty for wifi_charging.
 */
data class CueDraft(val type: String, val value: String)

/** SOTA plan 2.1 - one extracted commitment: what the user said they would do (+ when, + on what cue). */
data class CommitmentDraft(val text: String, val dueAt: Long? = null, val cue: CueDraft? = null)

internal const val COMMITMENT_MAX_ITEMS = 3
internal const val COMMITMENT_MIN_CHARS = 8
internal const val COMMITMENT_MAX_CHARS = 200

/** A cue value longer than this is not a name, an app or a keyword: the cue is dropped. */
internal const val CUE_VALUE_MAX_CHARS = 60

/**
 * A cue from its type and value, or null when the type is unknown, the value is missing (every
 * type but wifi_charging needs one) or longer than [CUE_VALUE_MAX_CHARS]. Shared by the extractor
 * and the `commitments` tool.
 */
internal fun cueDraftOf(type: String?, value: String?): CueDraft? {
    val kind = type?.trim()?.lowercase()?.takeIf { it in CueTypes.ALL } ?: return null
    if (kind == CueTypes.WIFI_CHARGING) return CueDraft(kind, "")
    val text = value?.trim()?.replace('\n', ' ')
        ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        ?: return null
    if (text.length > CUE_VALUE_MAX_CHARS) return null
    return CueDraft(kind, text)
}

/** The optional `"cue":{"type":"...","value":"..."}` of one extracted item. */
private fun parseCueDraft(element: JsonElement?): CueDraft? {
    val obj = element as? JsonObject ?: return null
    return cueDraftOf(
        type = (obj["type"] as? JsonPrimitive)?.contentOrNull,
        value = (obj["value"] as? JsonPrimitive)?.contentOrNull,
    )
}

/** Due dates outside [now - 1 day, now + 366 days] are treated as "no date" noise. */
private const val COMMITMENT_MAX_PAST_MS = 86_400_000L
private const val COMMITMENT_MAX_HORIZON_DAYS = 366L

/**
 * SOTA plan 2.1 - strict JSON contract:
 * {"commitments":[{"text":"...","due":"2026-10-09T18:00"}]}
 * `due` is a device-local ISO date-time WITHOUT zone, or null when the user gave no
 * concrete time. Never asks questions, never stores secrets.
 */
internal fun buildCommitmentExtractionPrompt(
    exchange: String,
    now: ZonedDateTime = ZonedDateTime.now(),
): String = buildString {
    appendLine("Extract COMMITMENTS the USER made in this exchange: things the user said they")
    appendLine("would do or should be reminded about. Reply with ONLY a JSON object of the form")
    appendLine("{\"commitments\":[{\"text\":\"...\",\"due\":\"2026-10-09T18:00\"},{\"text\":\"...\",\"due\":null}]} and nothing else.")
    appendCommitmentExtractionRules(now)
    appendLine()
    appendLine("Exchange:")
    append(exchange)
}

private val COMMITMENT_NOW_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm", Locale.ENGLISH)

/** The commitment rule block, shared by the standalone and combined
 *  prompts so their wording cannot drift (memory plan 3.3 added the optional cue). */
internal fun StringBuilder.appendCommitmentExtractionRules(now: ZonedDateTime = ZonedDateTime.now()) {
    appendLine("Rules:")
    appendLine("- Now: ${now.format(COMMITMENT_NOW_FORMAT)} (${now.zone.id}). Resolve \"tomorrow\", \"on Friday\", \"in 2 hours\" from it.")
    appendLine("- At most 3; only the USER's own commitments (never the assistant's suggestions, questions, or hypotheticals).")
    appendLine("- Each text 8..200 chars, self-contained, imperative third person (\"Send Sarah the draft\").")
    appendLine("- due: ONLY when the user stated a concrete day: a local date-time (YYYY-MM-DDTHH:MM) when he also gave a time, the date YYYY-MM-DD alone when he gave no time (never make up an hour); otherwise null. Never invent dates.")
    appendLine("- cue: add \"cue\":{\"type\":\"...\",\"value\":\"...\"} ONLY when the user tied the task to a situation, in any language:")
    appendLine("  \"when Ilqar writes\" -> {\"type\":\"person\",\"value\":\"Ilqar\"}; \"when I open Gmail\" -> {\"type\":\"app\",\"value\":\"Gmail\"};")
    appendLine("  \"next time I'm at the office\" -> {\"type\":\"place\",\"value\":\"office\"}; \"when I'm home and charging\" -> {\"type\":\"wifi_charging\",\"value\":\"\"};")
    appendLine("  \"before standup\" -> {\"type\":\"calendar\",\"value\":\"standup\"}; \"when we talk about the budget\" -> {\"type\":\"topic\",\"value\":\"budget\"}.")
    appendLine("  Value: the name, app, place, event title words or 1-3 keywords as the user said them, at most 60 chars. Never invent a cue; otherwise leave it out.")
    appendLine("- Never store secrets or sensitive personal data.")
    appendLine("- If nothing qualifies, reply {\"commitments\":[]}.")
}

/**
 * Parse the extraction reply. Accepts an optional ```json fence; drops malformed items;
 * caps at [COMMITMENT_MAX_ITEMS]; resolves `due` against [zone]; never throws.
 */
internal fun parseCommitments(
    raw: String,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): List<CommitmentDraft> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    val unfenced = if (trimmed.startsWith("```")) {
        val body = trimmed.removePrefix("```json").removePrefix("```")
        val end = body.indexOf("```")
        (if (end >= 0) body.substring(0, end) else body).trim()
    } else {
        trimmed
    }
    val start = unfenced.indexOf('{')
    val end = unfenced.lastIndexOf('}')
    if (start < 0 || end <= start) return emptyList()
    val root = runCatching {
        Json.parseToJsonElement(unfenced.substring(start, end + 1)).jsonObject
    }.getOrNull() ?: return emptyList()
    val items = root["commitments"] as? JsonArray ?: return emptyList()
    return items.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val text = obj["text"]?.jsonPrimitive?.contentOrNull
            ?.trim()?.replace('\n', ' ')
            ?.takeIf { it.length in COMMITMENT_MIN_CHARS..COMMITMENT_MAX_CHARS }
            ?: return@mapNotNull null
        val due = obj["due"]?.jsonPrimitive?.contentOrNull
            ?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            ?.let { parseDue(it, nowMs, zone) }
        CommitmentDraft(text, due, parseCueDraft(obj["cue"]))
    }.take(COMMITMENT_MAX_ITEMS)
}

/** A day he named with no time is due at this hour: morning, never midnight. */
private const val DAY_ONLY_DUE_HOUR = 9

/**
 * ISO local date-time (or a date alone, which is 09:00) -> epoch ms, bounded to a sane horizon;
 * null when unusable.
 */
private fun parseDue(value: String, nowMs: Long, zone: ZoneId): Long? {
    return try {
        val text = value.trim()
        val local = if ('T' in text) LocalDateTime.parse(text) else java.time.LocalDate.parse(text).atTime(DAY_ONLY_DUE_HOUR, 0)
        val ms = local
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val horizon = nowMs + COMMITMENT_MAX_HORIZON_DAYS * 86_400_000L
        if (ms >= nowMs - COMMITMENT_MAX_PAST_MS && ms <= horizon) ms else null
    } catch (_: DateTimeParseException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

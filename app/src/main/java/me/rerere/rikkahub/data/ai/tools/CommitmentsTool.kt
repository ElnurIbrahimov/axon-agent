package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.parseIsoDay
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.commitments.cueDraftOf
import me.rerere.rikkahub.data.commitments.cueValueText
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.data.intentions.CueOrigins
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.intentions.spec
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

private const val ACTION_LIST = "list"
private const val ACTION_ADD = "add"
private const val ACTION_CLOSE = "close"

/** Most loops one list returns. */
private const val LIST_LIMIT = 40

private fun actionOf(input: JsonElement): String? =
    ((input as? JsonObject)?.get("action") as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()

private fun stringArg(input: JsonElement, key: String): String? =
    ((input as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private val DUE_TIME = Regex("""T(\d{2}):(\d{2})$""")

/** "2026-12-03" (9 in the morning) or "2026-12-03T18:30", as epoch ms in [zone]; null for anything else. */
internal fun commitmentDueMs(raw: String?, zone: ZoneId = ZoneId.systemDefault()): Long? {
    val text = raw?.trim() ?: return null
    val day = parseIsoDay(text.substringBefore('T')) ?: return null
    val time = DUE_TIME.find(text)?.destructured?.let { (h, m) ->
        val hour = h.toInt()
        val minute = m.toInt()
        if (hour in 0..23 && minute in 0..59) LocalTime.of(hour, minute) else return null
    } ?: LocalTime.of(9, 0)
    return day.atTime(time).atZone(zone).toInstant().toEpochMilli()
}

/** Memory plan 3.3 - a loop's cue as the list and add replies show it: type, value in his words, state. */
private fun JsonObjectBuilder.putCue(row: IntentionCueEntity) {
    put("cue_type", row.cueType)
    row.spec()?.let(::cueValueText)?.takeIf { it.isNotEmpty() }?.let { put("cue", it) }
    put("cue_state", row.state)
}

/**
 * M5 - the owner's open loops (promises and to-dos noted from chats, also on the Today page):
 * list them, add one, or close one. Listing never asks; adding and closing ask like any write.
 */
fun commitmentsTool(store: CommitmentStore, conversationId: String?): Tool = Tool(
    // M5 - the one tool raised past the 240 budget: the owner's open loops, which only the Today
    // page could see or close.
    name = "commitments",
    description = """
        The owner's open loops: promises and to-dos noted from chats (the Today page shows the same list).
        action list: the open and snoozed ones, with ids, due dates and any cue with its state. action add: a new one
        (text, optional due as YYYY-MM-DD or YYYY-MM-DDTHH:MM, optional cue_type + cue when the owner tied it to a
        situation: person = who writes, app = the app he opens, place = a place name, wifi_charging = home and
        charging (no cue text), calendar = words of the event title, topic = keywords; the reminder then waits for
        that moment). action close: mark one done by id, or status dropped when it no longer applies. Use it when the
        owner asks what they still owe or to tick one off; never close a loop the owner did not say is finished.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(ACTION_LIST); add(ACTION_ADD); add(ACTION_CLOSE) })
                })
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "close: the loop's id from list")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "add: what is owed, in a short sentence")
                })
                put("due", buildJsonObject {
                    put("type", "string")
                    put("description", "add: YYYY-MM-DD or YYYY-MM-DDTHH:MM, only when the owner named a time")
                })
                put("cue_type", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { CueTypes.ALL.forEach { add(it) } })
                    put("description", "add: the situation that should bring it back, only when the owner named one")
                })
                put("cue", buildJsonObject {
                    put("type", "string")
                    put("description", "add: with cue_type, the person, app, place, event title words or keywords (max 60 chars); none for wifi_charging")
                })
                put("status", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(CommitmentStatus.DONE); add(CommitmentStatus.DROPPED) })
                    put("description", "close: done (default) or dropped")
                })
            },
            required = listOf("action"),
        )
    },
    // Reading the list is free; a change to it asks.
    needsApproval = { input -> actionOf(input) != ACTION_LIST },
    execute = { input ->
        val out = when (val action = actionOf(input)) {
            ACTION_LIST -> {
                store.reopenDueSnoozes()
                val zone = ZoneId.systemDefault()
                val open = store.allFlow.first()
                    .filter { it.status == CommitmentStatus.OPEN || it.status == CommitmentStatus.SNOOZED }
                    .sortedWith(compareBy({ it.dueAt == null }, { it.dueAt }))
                val cues = store.cues()
                buildJsonObject {
                    put("count", open.size)
                    put("loops", buildJsonArray {
                        open.take(LIST_LIMIT).forEach { row ->
                            add(buildJsonObject {
                                put("id", row.id)
                                put("text", row.text)
                                put("status", row.status)
                                row.dueAt?.let { put("due", Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime().toString()) }
                                cues[row.id]?.let { putCue(it) }
                            })
                        }
                    })
                }
            }
            ACTION_ADD -> {
                val text = stringArg(input, "text")?.take(300)
                    ?: return@Tool listOf(UIMessagePart.Text(toolError("text_required")))
                val rawDue = stringArg(input, "due")
                val due = commitmentDueMs(rawDue)
                if (rawDue != null && due == null) return@Tool listOf(UIMessagePart.Text(toolError("bad_due", rawDue)))
                // Memory plan 3.3 - a cue is checked before anything is written, so a bad one adds nothing.
                val rawCueType = stringArg(input, "cue_type")
                val rawCue = stringArg(input, "cue")
                val cue = if (rawCueType == null && rawCue == null) {
                    null
                } else {
                    cueDraftOf(rawCueType, rawCue)
                        ?: return@Tool listOf(UIMessagePart.Text(toolError("bad_cue", listOfNotNull(rawCueType, rawCue).joinToString(": "))))
                }
                val id = store.add(text, dueAt = due, sourceConversationId = conversationId)
                // The agent adds a cue at his request, so it is armed at once.
                if (cue != null) store.attachCue(id, cue, CueOrigins.TOOL, armed = true)
                val cueRow = if (cue != null) store.cues()[id] else null
                val saved = store.allFlow.first().any { it.id == id } && (cue == null || cueRow != null)
                buildJsonObject {
                    put("id", id)
                    put("text", text)
                    cueRow?.let { putCue(it) }
                    if (cue != null && cueRow == null) put("cue_attached", false)
                }.withEffect(if (saved) ToolEffect.VERIFIED else ToolEffect.UNKNOWN)
            }
            ACTION_CLOSE -> {
                val id = stringArg(input, "id") ?: return@Tool listOf(UIMessagePart.Text(toolError("id_required")))
                val status = stringArg(input, "status")?.lowercase()?.takeIf { it == CommitmentStatus.DROPPED } ?: CommitmentStatus.DONE
                if (!store.setStatus(id, status)) return@Tool listOf(UIMessagePart.Text(toolError("unknown_id", id)))
                val closed = store.allFlow.first().any { it.id == id && it.status == status }
                buildJsonObject {
                    put("id", id)
                    put("status", status)
                }.withEffect(if (closed) ToolEffect.VERIFIED else ToolEffect.UNKNOWN)
            }
            else -> return@Tool listOf(UIMessagePart.Text(toolError("unknown_action", action.orEmpty())))
        }
        listOf(UIMessagePart.Text(out.toString()))
    },
)

private fun toolError(code: String, detail: String? = null): String = buildJsonObject {
    put("error", code)
    detail?.let { put("detail", it) }
}.withEffect(ToolEffect.FAILED).toString()

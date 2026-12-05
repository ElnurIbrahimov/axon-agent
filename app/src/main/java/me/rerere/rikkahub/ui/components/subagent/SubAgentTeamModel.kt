package me.rerere.rikkahub.ui.components.subagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.ui.monogramTint
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln

/*
 * Pure logic behind the in-chat team card, the grouped join card and the read-only transcript:
 * what the model asked for, what the engine reported, what is live, merged into one lane per
 * member. Kept free of Compose so every rule here has a JVM test.
 */

const val SUBAGENT_DISPATCH_TOOL = "subagent_dispatch"

/** The title the engine gives a sub-agent's own chat. */
const val SUB_AGENT_TITLE_PREFIX = "[Sub-agent] "

/**
 * A dispatch he let run (or a chat grant let through) is drawn as the team card in the reply,
 * never folded into the steps. While it waits for his OK it stays a step, where the approval card
 * lives; a denied one, or one still streaming in, stays a step too.
 */
fun UIMessagePart.isSubAgentTeamCard(): Boolean {
    if (this !is UIMessagePart.Tool || toolName != SUBAGENT_DISPATCH_TOOL) return false
    return when (approvalState) {
        is ToolApprovalState.Approved -> true
        // Auto is also the state of a call still streaming in: only one that started (or ran) counts.
        is ToolApprovalState.Auto -> isExecuted || executionStartedAt != null
        else -> false
    }
}

// ---- what the model asked for ----

/** One member's brief from the dispatch's input. */
data class TeamBrief(val agent: String?, val task: String, val label: String?)

/** `tasks: [{agent, task, label}]`, or the single `task` (with `agent` and `label`) of a lone dispatch. */
fun teamBriefsOf(arguments: JsonElement?): List<TeamBrief> {
    val obj = arguments as? JsonObject ?: return emptyList()
    val tasks = obj["tasks"] as? JsonArray
    if (!tasks.isNullOrEmpty()) {
        return tasks.mapNotNull { item ->
            when (item) {
                is JsonObject -> item.text("task")?.let { TeamBrief(agent = item.text("agent"), task = it, label = item.text("label")) }
                is JsonPrimitive -> item.contentOrNull?.takeIf { it.isNotBlank() }?.let { TeamBrief(agent = null, task = it, label = null) }
                else -> null
            }
        }
    }
    val task = obj.text("task") ?: return emptyList()
    return listOf(TeamBrief(agent = obj.text("agent"), task = task, label = obj.text("label")))
}

// ---- what the engine reported ----

/** One member of the dispatch's result envelope. */
data class EnvelopeMember(
    val id: String? = null,
    val agent: String? = null,
    val label: String? = null,
    val status: String? = null,
    val result: String? = null,
    val error: String? = null,
    val steps: Int? = null,
    val toolsUsed: List<String> = emptyList(),
    val searches: Int? = null,
    val sourcesRead: Int? = null,
    val tokens: Long? = null,
    val seconds: Long? = null,
    val childConversationId: String? = null,
)

/** The dispatch's result: a team, a lone run (older chats), or why it could not start ([error]). */
data class TeamEnvelope(
    val teamId: String? = null,
    val status: String? = null,
    val members: List<EnvelopeMember> = emptyList(),
    val note: String? = null,
    val error: String? = null,
)

private val envelopeJson = Json { ignoreUnknownKeys = true }

/**
 * The envelope in the tool's output: null while it has none (still running) or when it is some
 * other object; a plain-text output (a cut-off, a provider error) is the team's error.
 */
fun parseTeamEnvelope(output: List<UIMessagePart>): TeamEnvelope? {
    val text = output.filterIsInstance<UIMessagePart.Text>().firstOrNull { it.text.isNotBlank() }?.text ?: return null
    val element = try {
        envelopeJson.parseToJsonElement(text)
    } catch (notJson: IllegalArgumentException) {
        null
    }
    val obj = element as? JsonObject ?: return TeamEnvelope(error = text.trim().take(MAX_ERROR_CHARS))
    val members = obj["members"] as? JsonArray
    return when {
        members != null -> TeamEnvelope(
            teamId = obj.text("team"),
            status = obj.text("status"),
            members = members.mapNotNull { (it as? JsonObject)?.let(::teamMember) },
            note = obj.text("note"),
            error = obj.text("error")?.let { obj.text("detail") ?: it },
        )
        obj.text("id") != null -> TeamEnvelope(
            teamId = obj.text("team"),
            status = obj.text("status"),
            members = listOf(loneRun(obj)),
        )
        obj.text("error") != null -> TeamEnvelope(error = obj.text("detail") ?: obj.text("error"))
        else -> null
    }
}

private fun teamMember(m: JsonObject): EnvelopeMember = EnvelopeMember(
    id = m.text("id"),
    agent = m.text("agent"),
    label = m.text("label"),
    status = m.text("status"),
    result = m.text("result"),
    error = m.text("error"),
    steps = m.long("steps")?.toInt(),
    toolsUsed = (m["tools_used"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
    searches = m.long("searches")?.toInt(),
    sourcesRead = m.long("sources_read")?.toInt(),
    tokens = m.long("tokens"),
    seconds = m.long("seconds"),
    childConversationId = m.text("child_conversation_id"),
)

/** The single-run envelope older dispatches returned (`encodeRun`). */
private fun loneRun(o: JsonObject): EnvelopeMember {
    val started = o.long("started_at_ms")
    val finished = o.long("finished_at_ms")
    val tokens = (o.long("tokens_in") ?: 0L) + (o.long("tokens_out") ?: 0L)
    return EnvelopeMember(
        id = o.text("id"),
        agent = o.text("agent"),
        label = o.text("label"),
        status = o.text("status"),
        result = o.text("result"),
        error = o.text("error"),
        steps = o.long("trip_count")?.toInt(),
        tokens = tokens.takeIf { it > 0 },
        seconds = if (started != null && finished != null) ((finished - started) / 1000).coerceAtLeast(0) else null,
        childConversationId = o.text("child_conversation_id"),
    )
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.long(key: String): Long? {
    val value = this[key] as? JsonPrimitive ?: return null
    return value.longOrNull ?: value.doubleOrNull?.toLong()
}

/** A status word from the envelope, the registry or the ledger, as the lane shows it. */
fun memberStateOfStatus(status: String?): MemberState = when (status?.trim()?.lowercase()) {
    null, "", "pending", "queued" -> MemberState.QUEUED
    "succeeded", "success", "done", "completed", "ok" -> MemberState.DONE
    "failed", "error", "timed_out", "timeout", "process_lost" -> MemberState.FAILED
    "cancelled", "canceled", "stopped" -> MemberState.STOPPED
    "needs_you", "awaiting_approval" -> MemberState.NEEDS_YOU
    // "running", or a word not known yet: still at work.
    else -> MemberState.THINKING
}

fun memberStateOf(status: SubAgentStatus): MemberState = memberStateOfStatus(status.name)

val MemberState.terminal: Boolean
    get() = this == MemberState.DONE || this == MemberState.FAILED || this == MemberState.STOPPED ||
        this == MemberState.PASSED || this == MemberState.REACTED

val MemberState.working: Boolean
    get() = this == MemberState.THINKING || this == MemberState.TOOL || this == MemberState.WRITING

/** What the ring around a member's face shows. */
fun ringOf(state: MemberState): RingPresence = when (state) {
    MemberState.QUEUED -> RingPresence.QUEUED
    MemberState.THINKING -> RingPresence.THINKING
    MemberState.TOOL, MemberState.WRITING -> RingPresence.WORKING
    MemberState.DONE, MemberState.REACTED -> RingPresence.DONE
    MemberState.FAILED -> RingPresence.FAILED
    MemberState.NEEDS_YOU -> RingPresence.NEEDS_YOU
    MemberState.PASSED -> RingPresence.PASSED
    MemberState.STOPPED -> RingPresence.IDLE
}

// ---- one lane per member ----

data class TeamLane(
    /** Stable for the card's life: the brief's slot, so a lane keeps its place as data fills in. */
    val key: String,
    val runId: String? = null,
    val name: String = "",
    /** The brief's own label when it says more than the name ("papers"). */
    val label: String? = null,
    val agentId: String? = null,
    val brief: String? = null,
    val state: MemberState = MemberState.QUEUED,
    /** What it is doing now, in his words ("Searching the web"); null = say the state. */
    val activity: String? = null,
    val planDone: Int? = null,
    val planTotal: Int? = null,
    val steps: Int = 0,
    val tail: String = "",
    val result: String? = null,
    val error: String? = null,
    val tokens: Long = 0,
    val costUsd: Double? = null,
    val searches: Int = 0,
    val sourcesRead: Int = 0,
    val startedAtMs: Long? = null,
    val endedAtMs: Long? = null,
    /** How long it took, from the envelope; used when no timestamps survive. */
    val seconds: Long? = null,
    val childConversationId: String? = null,
) {
    val terminal: Boolean get() = state.terminal
}

data class TeamView(
    val teamId: String? = null,
    val lanes: List<TeamLane> = emptyList(),
    val note: String? = null,
    /** Why the whole team could not start. */
    val error: String? = null,
) {
    val running: Boolean get() = lanes.any { !it.terminal }
}

/**
 * The lanes of one dispatch. The freshest source wins field by field: live state, then the
 * registry's run, then the envelope, then the brief. A terminal state from any source beats a
 * working one (a stale "running" envelope after the run ended). With an envelope the lanes follow
 * its members; before it (a team still at work) they follow the briefs, matched to started runs
 * by name, and a brief with no run yet waits as Queued. [interrupted]: the call ended with no
 * result and nothing is running for it, so a lane still waiting reads as stopped.
 */
fun buildTeamView(
    briefs: List<TeamBrief>,
    envelope: TeamEnvelope?,
    live: List<MemberLive>,
    runs: List<SubAgentRun>,
    interrupted: Boolean = false,
): TeamView {
    val liveById = live.associateBy { it.runId }
    val runById = runs.associateBy { it.id }
    val members = envelope?.members.orEmpty()
    val lanes = mutableListOf<TeamLane>()
    val used = mutableSetOf<String>()
    val cannotStart = envelope?.error != null && members.isEmpty()
    if (members.isNotEmpty()) {
        members.forEachIndexed { index, member ->
            val brief = if (briefs.size == members.size) briefs[index] else briefs.firstOrNull { it.names(member.agent) }
            member.id?.let { used += it }
            lanes += mergeLane("lane-$index", brief, member, member.id?.let(liveById::get), member.id?.let(runById::get), interrupted)
        }
    } else {
        val pool = (live.sortedBy { it.startedAtMs }.map { it.runId } + runs.sortedBy { it.startedAtMs }.map { it.id })
            .distinct()
            .toMutableList()
        fun nameOf(id: String) = liveById[id]?.agentName ?: runById[id]?.label
        briefs.forEachIndexed { index, brief ->
            val id = if (cannotStart) null else pool.firstOrNull { brief.names(nameOf(it)) } ?: pool.firstOrNull()
            if (id != null) {
                pool.remove(id)
                used += id
            }
            val lane = mergeLane("lane-$index", brief, null, id?.let(liveById::get), id?.let(runById::get), interrupted)
            lanes += if (cannotStart) lane.copy(state = MemberState.FAILED) else lane
        }
    }
    // Runs this call started that no brief or member names (an input that could not be read).
    (live.sortedBy { it.startedAtMs }.map { it.runId } + runs.sortedBy { it.startedAtMs }.map { it.id })
        .distinct()
        .filter { it !in used }
        .forEach { id -> lanes += mergeLane(id, null, null, liveById[id], runById[id], interrupted) }
    return TeamView(
        teamId = envelope?.teamId ?: live.firstNotNullOfOrNull { it.teamId } ?: runs.firstNotNullOfOrNull { it.teamId },
        lanes = lanes,
        note = envelope?.note,
        error = envelope?.error,
    )
}

/** Whether [name] is this brief's agent (or, for a lone dispatch, its label). */
private fun TeamBrief.names(name: String?): Boolean {
    val wanted = name?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return agent?.trim().equals(wanted, ignoreCase = true) || label?.trim().equals(wanted, ignoreCase = true)
}

private fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

private fun mergeLane(
    key: String,
    brief: TeamBrief?,
    member: EnvelopeMember?,
    live: MemberLive?,
    run: SubAgentRun?,
    interrupted: Boolean,
): TeamLane {
    val name = live?.agentName.nonBlank() ?: member?.agent.nonBlank() ?: brief?.agent.nonBlank()
        ?: member?.label.nonBlank() ?: brief?.label.nonBlank() ?: run?.label.nonBlank() ?: ""
    val label = (brief?.label.nonBlank() ?: member?.label.nonBlank())?.takeIf { !it.equals(name, ignoreCase = true) }
    val states = listOfNotNull(live?.state, run?.status?.let(::memberStateOf), member?.status?.let(::memberStateOfStatus))
    val state = states.firstOrNull { it.terminal }
        ?: states.firstOrNull()
        ?: if (interrupted) MemberState.STOPPED else MemberState.QUEUED
    return TeamLane(
        key = key,
        runId = live?.runId ?: run?.id ?: member?.id,
        name = name,
        label = label,
        agentId = live?.agentId ?: run?.agentId,
        brief = brief?.task ?: run?.task,
        state = state,
        activity = live?.activity.nonBlank()?.takeIf { !state.terminal },
        planDone = live?.planDone,
        planTotal = live?.planTotal,
        steps = live?.steps?.takeIf { it > 0 } ?: run?.tripCount?.takeIf { it > 0 } ?: member?.steps ?: 0,
        tail = live?.tail.orEmpty(),
        result = run?.result.nonBlank() ?: member?.result.nonBlank(),
        error = run?.error.nonBlank() ?: member?.error.nonBlank(),
        tokens = live?.tokens?.takeIf { it > 0 } ?: run?.let { it.tokensIn + it.tokensOut }?.takeIf { it > 0 } ?: member?.tokens ?: 0,
        costUsd = live?.costUsd,
        searches = live?.searches?.takeIf { it > 0 } ?: member?.searches ?: 0,
        sourcesRead = live?.sourcesRead?.takeIf { it > 0 } ?: member?.sourcesRead ?: 0,
        startedAtMs = live?.startedAtMs ?: run?.startedAtMs,
        endedAtMs = live?.endedAtMs ?: run?.finishedAtMs,
        seconds = member?.seconds,
        childConversationId = live?.childConversationId.nonBlank() ?: run?.childConversationId.nonBlank()
            ?: member?.childConversationId.nonBlank(),
    )
}

/**
 * After a restart a background team's envelope still says "running" and nothing in memory knows
 * the run: the ledger row says how it ended (boot recovery marks a lost one).
 */
fun applyLedger(view: TeamView, rows: Map<String, AgentRun>, childOf: (AgentRun) -> String? = { null }): TeamView {
    if (rows.isEmpty()) return view
    return view.copy(
        lanes = view.lanes.map { lane ->
            val row = lane.runId?.let(rows::get) ?: return@map lane
            val state = memberStateOfStatus(row.status)
            if (lane.terminal || !state.terminal) return@map lane
            lane.copy(
                state = state,
                activity = null,
                error = lane.error ?: row.lastError.nonBlank(),
                startedAtMs = lane.startedAtMs ?: row.startedAtMs,
                endedAtMs = lane.endedAtMs ?: row.finishedAtMs,
                childConversationId = lane.childConversationId ?: childOf(row),
            )
        },
    )
}

/** The live members one dispatch started: by its call id, or by the run ids its envelope names. */
fun liveOfCall(members: Map<String, MemberLive>, toolCallId: String, runIds: Set<String>): List<MemberLive> =
    members.values
        .filter { (toolCallId.isNotBlank() && it.parentToolCallId == toolCallId) || it.runId in runIds }
        .sortedBy { it.startedAtMs }

/** The registry's runs of one dispatch, the same way. */
fun runsOfCall(runs: Map<String, SubAgentRun>, toolCallId: String, runIds: Set<String>): List<SubAgentRun> =
    runs.values
        .filter { (toolCallId.isNotBlank() && it.parentToolCallId == toolCallId) || it.id in runIds }
        .sortedBy { it.startedAtMs }

/** The newest words of a live tail as one line of plain text, from a word start: "…reading the second paper now". */
fun liveTailText(tail: String, maxChars: Int = LIVE_TAIL_MAX_CHARS): String {
    val flat = tail.replace(Regex("""[*`#>]"""), "").replace(Regex("""\s+"""), " ").trim()
    if (flat.length <= maxChars) return flat
    val cut = flat.substring(flat.length - maxChars)
    val space = cut.indexOf(' ')
    val start = if (space in 0 until maxChars / 3) space + 1 else 0
    return "…" + cut.substring(start)
}

private const val LIVE_TAIL_MAX_CHARS = 180

/** Lanes the card cannot place from memory: still "running" with no live state and no registry run. */
fun lanesToLookUp(view: TeamView, known: Set<String>): List<String> =
    view.lanes.filter { !it.terminal }.mapNotNull { it.runId }.filter { it !in known }

// ---- the header and footer ----

data class TeamCounts(
    val working: Int = 0,
    val queued: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
    val stopped: Int = 0,
    val needsYou: Int = 0,
)

fun TeamView.counts(): TeamCounts = TeamCounts(
    working = lanes.count { it.state.working },
    queued = lanes.count { it.state == MemberState.QUEUED },
    done = lanes.count { it.state == MemberState.DONE || it.state == MemberState.REACTED },
    failed = lanes.count { it.state == MemberState.FAILED },
    stopped = lanes.count { it.state == MemberState.STOPPED || it.state == MemberState.PASSED },
    needsYou = lanes.count { it.state == MemberState.NEEDS_YOU },
)

fun TeamView.tokens(): Long = lanes.sumOf { it.tokens }

/** What the team cost, when any member's cost is known. */
fun TeamView.costUsd(): Double? = lanes.mapNotNull { it.costUsd }.takeIf { it.isNotEmpty() }?.sum()

/** How long a lane has worked: to now while it runs, to its end once done; the envelope's figure otherwise. */
fun laneSeconds(lane: TeamLane, nowMs: Long): Long? {
    val start = lane.startedAtMs?.takeIf { it > 0 }
    if (start != null) {
        val end = lane.endedAtMs ?: if (lane.terminal) null else nowMs
        if (end != null) return ((end - start) / 1000).coerceAtLeast(0)
    }
    return lane.seconds
}

/** The team's time: first start to last end (to now while any runs); members run side by side. */
fun teamSeconds(view: TeamView, nowMs: Long): Long? {
    val start = view.lanes.mapNotNull { it.startedAtMs?.takeIf { s -> s > 0 } }.minOrNull()
    if (start != null) {
        val end = if (view.running) nowMs else view.lanes.mapNotNull { it.endedAtMs }.maxOrNull()
        if (end != null) return ((end - start) / 1000).coerceAtLeast(0)
    }
    return view.lanes.mapNotNull { laneSeconds(it, nowMs) }.maxOrNull()
}

/** "0:42", "12:05", "1:02:03": a running clock. */
fun clockLabel(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    val hours = s / 3600
    val minutes = (s % 3600) / 60
    val secs = s % 60
    return if (hours > 0) {
        "$hours:${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    } else {
        "$minutes:${secs.toString().padStart(2, '0')}"
    }
}

/** "12s", "1m 12s", "1h 2m": a finished length. */
fun durationLabel(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    val hours = s / 3600
    val minutes = (s % 3600) / 60
    val secs = s % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m ${secs}s"
        else -> "${secs}s"
    }
}

/** "950", "1.2k", "18k", "1.2M". */
fun compactTokens(tokens: Long): String = when {
    tokens < 1_000 -> tokens.coerceAtLeast(0).toString()
    tokens < 10_000 -> oneDecimal(tokens / 1_000.0) + "k"
    tokens < 1_000_000 -> "${tokens / 1_000}k"
    else -> oneDecimal(tokens / 1_000_000.0) + "M"
}

private fun oneDecimal(value: Double): String {
    val tenths = Math.round(value * 10)
    return if (tenths % 10 == 0L) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
}

/** "$0.004", "$0.06", "$1.25", "<$0.001": a team's cost is usually a fraction of a cent. */
fun teamCostLabel(usd: Double): String = when {
    usd <= 0.0 -> "$0"
    usd < 0.001 -> "<$0.001"
    usd < 0.1 -> {
        val cents = java.math.BigDecimal(usd).setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
        "$" + (if (cents.scale() < 2) cents.setScale(2) else cents).toPlainString()
    }
    else -> "$" + java.math.BigDecimal(usd).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
}

/**
 * The first sentence of a member's report, as one plain line: no Markdown marks, no list marker,
 * cut at a word near [maxChars]. A heading ("## Summary") is skipped when words follow it.
 */
fun firstSentence(text: String, maxChars: Int = FIRST_SENTENCE_MAX_CHARS): String {
    val lines = text.lineSequence().map { it.trim() }.filter { raw -> cleanLine(raw).any { it.isLetterOrDigit() } }.toList()
    val chosen = lines.firstOrNull { !it.startsWith("#") } ?: lines.firstOrNull() ?: return ""
    val first = cleanLine(chosen)
    var end = first.length
    for (i in first.indices) {
        val c = first[i]
        val endsHere = c in WIDE_SENTENCE_ENDS ||
            (c in SENTENCE_ENDS && (i + 1 == first.length || first[i + 1] == ' ') && !abbreviationBefore(first, i))
        if (endsHere && i >= MIN_SENTENCE_CHARS) {
            end = i + 1
            break
        }
    }
    val sentence = first.substring(0, end).trim()
    if (sentence.length <= maxChars) return sentence
    val cut = sentence.lastIndexOf(' ', maxChars - 1).takeIf { it > maxChars / 2 } ?: (maxChars - 1)
    return sentence.substring(0, cut).trimEnd(',', ';', ':', ' ') + "…"
}

private const val FIRST_SENTENCE_MAX_CHARS = 160
private const val MIN_SENTENCE_CHARS = 12
private const val SENTENCE_ENDS = ".!?"
private const val WIDE_SENTENCE_ENDS = "。！？"

/** "e.g." and "i.e." do not end a sentence. */
private fun abbreviationBefore(text: String, dot: Int): Boolean {
    val start = text.lastIndexOf(' ', dot).let { if (it < 0) 0 else it + 1 }
    val word = text.substring(start, dot + 1).lowercase()
    return word == "e.g." || word == "i.e." || word == "vs." || word == "etc." && dot + 1 < text.length
}

private fun cleanLine(raw: String): String {
    var line = raw.trim()
    while (line.startsWith("#") || line.startsWith(">")) line = line.drop(1).trimStart()
    val marker = line.indexOf(' ')
    if (marker in 1..4) {
        val head = line.substring(0, marker)
        val isMarker = head == "-" || head == "*" || head == "•" || head == "+" ||
            (head.length > 1 && head.dropLast(1).all { it.isDigit() } && (head.endsWith('.') || head.endsWith(')')))
        if (isMarker) line = line.substring(marker + 1).trimStart()
    }
    val out = StringBuilder(line.length)
    for (c in line) {
        when {
            c == '*' || c == '`' || c == '_' && out.lastOrNull()?.isLetterOrDigit() != true -> Unit
            c.isWhitespace() -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            else -> out.append(c)
        }
    }
    return out.toString().trim()
}

// ---- evidence ----

/** What a finished member showed for its claims, read from its own tool use. */
sealed interface Evidence {
    /** It searched and read pages: "Searched 2 · read 4" (a zero part is left out). */
    data class Counts(val searches: Int, val read: Int) : Evidence

    /** It searched but opened nothing: a warning. */
    data class Unread(val searches: Int) : Evidence

    /** Its report cites links, yet it read no page: a warning. */
    data object NoSources : Evidence
}

private val LINK = Regex("""https?://""")

/** The evidence chip of a finished lane; null when there is nothing to say (a writer that needs no sources). */
fun evidenceOf(lane: TeamLane): Evidence? {
    if (lane.state != MemberState.DONE) return null
    return when {
        lane.sourcesRead > 0 -> Evidence.Counts(lane.searches, lane.sourcesRead)
        lane.searches > 0 -> Evidence.Unread(lane.searches)
        lane.result?.let { LINK.containsMatchIn(it) } == true -> Evidence.NoSources
        else -> null
    }
}

// ---- faces ----

/**
 * The roster entry a member is: by its id first, then by name, the calling assistant's own roster
 * before the shared library. Null for an ad-hoc run.
 */
fun profileFor(agentId: String?, name: String, roster: List<SubAgentProfile>, shared: List<SubAgentProfile>): SubAgentProfile? {
    if (agentId != null) {
        (roster + shared).firstOrNull { it.id.toString() == agentId }?.let { return it }
    }
    val wanted = name.trim()
    if (wanted.isEmpty()) return null
    return roster.firstOrNull { it.name.trim().equals(wanted, ignoreCase = true) }
        ?: shared.firstOrNull { it.name.trim().equals(wanted, ignoreCase = true) }
}

/** A member's colour: the one he picked, else its roster entry's own, else one kept for its name. */
fun kilnFor(profile: SubAgentProfile?, name: String): Kiln =
    Kiln.fromWire(profile?.accent)
        ?: profile?.let { AgentColors.autoKiln(it.id) }
        ?: Kiln.entries[monogramTint(name) % Kiln.entries.size]

// ---- lanes coming and going ----

/**
 * The order to draw lanes in: [current], with each lane that just left kept where it was (right
 * after the lane before it) so it can fade out in place instead of the list jumping.
 */
fun mergeLaneOrder(previous: List<String>, current: List<String>): List<String> {
    val result = current.toMutableList()
    val present = current.toHashSet()
    previous.forEachIndexed { index, key ->
        if (key in present || key in result) return@forEachIndexed
        val anchor = previous.subList(0, index).lastOrNull { it in result }
        result.add(if (anchor == null) 0 else result.indexOf(anchor) + 1, key)
    }
    return result
}

// ---- the join message ----

/** A background team's join message: its typed parts as finished lanes. */
fun resultLanes(results: List<UIMessagePart.SubAgentResult>, live: Map<String, MemberLive>, runs: Map<String, SubAgentRun>): List<TeamLane> =
    results.mapIndexed { index, part ->
        val l = live[part.runId]
        val run = runs[part.runId]
        TeamLane(
            key = "result-$index-${part.runId}",
            runId = part.runId,
            name = l?.agentName.nonBlank() ?: part.label.nonBlank() ?: run?.label.nonBlank() ?: "",
            agentId = l?.agentId ?: run?.agentId,
            brief = run?.task,
            state = memberStateOfStatus(part.status).let { if (it.terminal) it else MemberState.DONE },
            result = part.result.nonBlank(),
            error = part.error.nonBlank(),
            tokens = l?.tokens?.takeIf { it > 0 } ?: run?.let { it.tokensIn + it.tokensOut } ?: 0,
            costUsd = l?.costUsd,
            searches = l?.searches ?: 0,
            sourcesRead = l?.sourcesRead ?: 0,
            startedAtMs = l?.startedAtMs ?: run?.startedAtMs,
            endedAtMs = l?.endedAtMs ?: run?.finishedAtMs,
            childConversationId = l?.childConversationId.nonBlank() ?: run?.childConversationId.nonBlank(),
        )
    }

// ---- the parent chat's cost ----

/** The parent's own cost plus what its sub-agents spent. */
fun plusChildCost(own: CostEstimate?, child: CostEstimate?): CostEstimate? = when {
    own == null -> child
    child == null || child.usd <= 0.0 -> own
    else -> CostEstimate(own.usd + child.usd, own.estimated || child.estimated)
}

/** Several priced chats as one; null when none could be priced. */
fun sumCosts(costs: List<CostEstimate?>): CostEstimate? {
    val priced = costs.filterNotNull()
    if (priced.isEmpty()) return null
    return CostEstimate(priced.sumOf { it.usd }, priced.any { it.estimated })
}

/** This chat's sub-agents still at work, and what they have spent so far. */
data class LiveChildCost(val runningIds: Set<String> = emptySet(), val runningUsd: Double = 0.0)

fun liveChildCost(members: Collection<MemberLive>, parentConversationId: String): LiveChildCost {
    val running = members.filter { it.parentConversationId == parentConversationId && it.endedAtMs == null && !it.state.terminal }
    return LiveChildCost(running.map { it.runId }.toSet(), running.sumOf { it.costUsd ?: 0.0 })
}

// ---- the read-only transcript ----

/**
 * Whether a chat is a sub-agent's own: a registered child run, or the engine's title. Such a chat
 * is a log: typing into it while it runs would race the engine and run under the child's
 * auto-approve.
 */
fun isSubAgentLogChat(conversationId: String, title: String, childConversationIds: Collection<String>): Boolean =
    conversationId in childConversationIds || title.startsWith(SUB_AGENT_TITLE_PREFIX)

/** Who did the work in a log chat, and for which chat; [parentConversationId] null when unknown. */
data class SubAgentLogSource(val agentName: String, val parentConversationId: String?, val runId: String?)

fun subAgentLogSource(
    conversationId: String,
    title: String,
    runs: Collection<SubAgentRun>,
    live: Collection<MemberLive>,
): SubAgentLogSource? {
    val member = live.firstOrNull { it.childConversationId == conversationId }
    val run = runs.firstOrNull { it.childConversationId == conversationId }
    val children = listOfNotNull(member?.childConversationId, run?.childConversationId)
    if (!isSubAgentLogChat(conversationId, title, children)) return null
    return SubAgentLogSource(
        agentName = member?.agentName.nonBlank() ?: run?.label.nonBlank() ?: agentNameFromTitle(title).orEmpty(),
        parentConversationId = member?.parentConversationId.nonBlank() ?: run?.parentChatId.nonBlank(),
        runId = member?.runId ?: run?.id,
    )
}

/** "[Sub-agent] Scout" -> "Scout". */
fun agentNameFromTitle(title: String): String? =
    title.takeIf { it.startsWith(SUB_AGENT_TITLE_PREFIX) }?.removePrefix(SUB_AGENT_TITLE_PREFIX).nonBlank()

private const val MAX_ERROR_CHARS = 400

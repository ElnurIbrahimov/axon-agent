package me.rerere.rikkahub.room

import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import kotlin.uuid.Uuid

/** Where a team task is. */
@Serializable
enum class TeamPhase { PLANNING, RUNNING, CHECK, REVIEW, FINAL, ASK_OWNER, DONE, CANCELLED }

/** One plan item's team details; the row itself (title, owner, status, result) is on the board. */
@Serializable
data class TeamItem(
    /** The member who does it (member id). */
    val assignee: String,
    /** "read": looks things up, changes nothing; "act": touches the phone or the outside world. */
    val kind: String = KIND_READ,
    val goal: String = "",
    val doneWhen: String = "",
    /** The worker's tool calls that show it is done (ids), checked by the app. */
    val evidence: List<String> = emptyList(),
    /** Their tool names, for the proof chips ("Web search"). */
    val proofTools: List<String> = emptyList(),
) {
    companion object {
        const val KIND_READ = "read"
        const val KIND_ACT = "act"
    }
}

/**
 * A team task in a room: the lead plans it as board items, workers do them (reads in parallel,
 * phone actions one at a time), the lead checks, one colleague reviews, and the lead writes the
 * answer. Kept in the room's config (one at a time per room); the items are board rows whose
 * round id is [id].
 */
@Serializable
data class TeamTaskState(
    val id: String,
    val goal: String,
    /** The lead's member id. */
    val lead: String,
    val phase: TeamPhase = TeamPhase.PLANNING,
    /** Worker turns used, against [turnCap]. */
    val turnsUsed: Int = 0,
    val turnCap: Int = RoomTaskFlow.TURN_CAP,
    val replansLeft: Int = 1,
    val reviewed: Boolean = false,
    /** Work batches in a row that finished nothing. */
    val stalls: Int = 0,
    /** ASK_OWNER: the phase the owner's answer goes back to. */
    val resumeTo: TeamPhase? = null,
    /** ASK_OWNER: what the team asks; null when it was paused by the owner's own message. */
    val question: String? = null,
    /** Board row id -> its team details, in plan order. */
    val items: Map<String, TeamItem> = emptyMap(),
    val reviewNotes: String? = null,
    /** The lead's final answer message. */
    val answerId: String? = null,
    val startedAtMs: Long = 0,
    /**
     * An owner message to nobody in particular that arrived while the task was paused (its id):
     * part of the task, or just chat? Nobody answers it until he says which
     * ([RoomTaskFlow.holdsAsChatOrTask]); null = no such question.
     */
    val chatOrTask: String? = null,
) {
    val active: Boolean get() = phase != TeamPhase.DONE && phase != TeamPhase.CANCELLED
}

/** What the team does next. */
sealed interface TeamStep {
    /** The lead plans, checks or writes the answer. */
    data class Lead(val member: Uuid, val phase: TeamPhase) : TeamStep

    /** These items' assignees work, at the same time (reads) or alone (an action). */
    data class Work(val items: List<String>) : TeamStep

    data class Review(val member: Uuid) : TeamStep

    /** Stop and wait for the owner. */
    data object Wait : TeamStep

    data object Finished : TeamStep
}

/** One cited item in the final answer and how well it is backed. */
data class TeamProof(val ref: String, val title: String, val by: String?, val verdict: Verdict, val tools: List<String>) {
    enum class Verdict { VERIFIED, UNVERIFIED, NOT_DONE, UNKNOWN }
}

/**
 * The team task's rules, pure: when it starts, what runs next, how each step moves it on, and
 * what the cues say. Every limit is here in code (turns, replans, one review, parallel reads).
 */
object RoomTaskFlow {
    /** Worker turns per task before the owner is asked. */
    const val TURN_CAP = 6

    /** Turns the owner's "carry on" adds. */
    const val OWNER_EXTRA_TURNS = 4

    const val MAX_PARALLEL_READS = 3
    const val MAX_ITEMS = 6

    /** Batches in a row that finish nothing before the owner is asked. */
    const val STALL_LIMIT = 2

    private val CARRY_ON = setOf(
        "carry on", "continue", "go on", "keep going", "继续",
        "davam et", "davam edin", "продолжай", "продолжайте", "devam et", "devam edin",
    )

    private val START = Regex("^\\s*(?:team\\s*task|teamtask|团队任务)\\s*[:：\\-–—]\\s*(.+)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val PROPOSAL = Regex("^\\s*TEAM TASK:\\s*(.+)$", RegexOption.MULTILINE)

    /** What the composer's Team task chip puts before the goal (read in every language). */
    const val STARTER = "Team task: "
    private val REF = Regex("\\[#([0-9a-fA-F]{4,36})\\]")
    private val DONE_WORD = Regex("(?m)^\\s*\\**DONE\\**\\s*[.!]?\\s*$")

    /** The goal of an owner message that starts a team task ("Team task: plan the weekend"). */
    fun goalOf(text: String): String? = START.find(text.trim())?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.take(GOAL_MAX)

    /** An agent's proposal line ("TEAM TASK: compare three hotels"), for the "Run as team task" button. */
    fun proposalIn(text: String): String? = PROPOSAL.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.take(GOAL_MAX)

    /** The short id a board row is shown and cited by. */
    fun shortId(id: String): String = id.replace("-", "").take(6)

    fun start(goal: String, lead: Uuid, id: String, nowMs: Long): TeamTaskState =
        TeamTaskState(id = id, goal = goal, lead = lead.toString(), startedAtMs = nowMs)

    /** The task's rows, in plan order. */
    fun rows(state: TeamTaskState, board: List<RoomTaskEntity>): List<RoomTaskEntity> {
        val byId = board.associateBy { it.id }
        return state.items.keys.mapNotNull { byId[it] }
    }

    private fun RoomTaskEntity.isFinished() =
        status == RoomTaskEntity.Status.DONE.wire || status == RoomTaskEntity.Status.DROPPED.wire

    private fun RoomTaskEntity.isWorkable() =
        status == RoomTaskEntity.Status.OPEN.wire || status == RoomTaskEntity.Status.CLAIMED.wire

    /** What runs next. */
    fun next(state: TeamTaskState, board: List<RoomTaskEntity>, members: List<Uuid>): TeamStep {
        val lead = parse(state.lead) ?: return TeamStep.Wait
        return when (state.phase) {
            TeamPhase.PLANNING, TeamPhase.CHECK, TeamPhase.FINAL -> TeamStep.Lead(lead, state.phase)
            TeamPhase.RUNNING -> {
                val batch = batch(state, board, members)
                if (batch.isEmpty()) TeamStep.Lead(lead, TeamPhase.CHECK) else TeamStep.Work(batch)
            }
            TeamPhase.REVIEW -> reviewer(state, members)?.let { TeamStep.Review(it) } ?: TeamStep.Lead(lead, TeamPhase.FINAL)
            TeamPhase.ASK_OWNER -> TeamStep.Wait
            TeamPhase.DONE, TeamPhase.CANCELLED -> TeamStep.Finished
        }
    }

    /**
     * The next batch: the first workable item, and if it only reads, up to [MAX_PARALLEL_READS]
     * reads with different assignees. An action always runs alone. Never past the turn cap.
     */
    fun batch(state: TeamTaskState, board: List<RoomTaskEntity>, members: List<Uuid>): List<String> {
        val left = (state.turnCap - state.turnsUsed).coerceAtLeast(0)
        if (left == 0) return emptyList()
        val roster = members.map { it.toString() }.toSet()
        val workable = rows(state, board).filter { it.isWorkable() }
        val first = workable.firstOrNull() ?: return emptyList()
        if (state.items[first.id]?.kind == TeamItem.KIND_ACT) return listOf(first.id)
        val picked = mutableListOf<String>()
        val busy = HashSet<String>()
        for (row in workable) {
            val item = state.items[row.id] ?: continue
            if (item.kind == TeamItem.KIND_ACT) break
            val who = item.assignee.takeIf { it in roster } ?: state.lead
            if (!busy.add(who)) continue
            picked += row.id
            if (picked.size >= minOf(MAX_PARALLEL_READS, left)) break
        }
        return picked
    }

    /** Who does an item: its assignee when still in the room, else the lead. */
    fun workerOf(state: TeamTaskState, itemId: String, members: List<Uuid>): Uuid? {
        val assignee = state.items[itemId]?.assignee
        return members.firstOrNull { it.toString() == assignee } ?: parse(state.lead)
    }

    private fun reviewer(state: TeamTaskState, members: List<Uuid>): Uuid? {
        val others = members.filter { it.toString() != state.lead }
        if (others.isEmpty()) return null
        // The colleague who did the least of the work looks at it with fresh eyes.
        return others.minBy { member -> state.items.values.count { it.assignee == member.toString() } }
    }

    /** After the lead's planning turn. */
    fun afterPlan(state: TeamTaskState, question: String?): TeamTaskState = when {
        state.items.isNotEmpty() -> state.copy(phase = TeamPhase.RUNNING)
        else -> state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.PLANNING, question = question ?: NO_PLAN)
    }

    /** After a work batch of [ran] turns; [doneBefore] items were finished before it. */
    fun afterWork(state: TeamTaskState, board: List<RoomTaskEntity>, doneBefore: Int, ran: Int): TeamTaskState {
        val doneNow = rows(state, board).count { it.status == RoomTaskEntity.Status.DONE.wire }
        val stalls = if (doneNow > doneBefore) 0 else state.stalls + 1
        return state.copy(phase = TeamPhase.CHECK, turnsUsed = state.turnsUsed + ran, stalls = stalls)
    }

    /**
     * After the lead's check. [replanned]: it changed the plan this turn. [question]: it asked
     * the owner something. [text]: what it wrote ("DONE" closes the work).
     */
    fun afterCheck(
        state: TeamTaskState,
        board: List<RoomTaskEntity>,
        members: List<Uuid>,
        text: String,
        question: String?,
        replanned: Boolean,
    ): TeamTaskState {
        val rows = rows(state, board)
        val allDone = rows.isNotEmpty() && rows.all { it.isFinished() }
        val workable = rows.any { it.isWorkable() }
        val turnsLeft = state.turnsUsed < state.turnCap
        return when {
            question != null -> state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.CHECK, question = question)
            allDone || DONE_WORD.containsMatchIn(text) -> finishWork(state, members)
            replanned && turnsLeft -> state.copy(phase = TeamPhase.RUNNING, stalls = 0)
            state.stalls >= STALL_LIMIT -> state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.CHECK, question = blockedQuestion(rows))
            workable && turnsLeft -> state.copy(phase = TeamPhase.RUNNING)
            !turnsLeft && workable -> state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.RUNNING, question = OUT_OF_TURNS)
            else -> state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = TeamPhase.CHECK, question = blockedQuestion(rows))
        }
    }

    private fun finishWork(state: TeamTaskState, members: List<Uuid>): TeamTaskState =
        if (!state.reviewed && members.any { it.toString() != state.lead }) {
            state.copy(phase = TeamPhase.REVIEW)
        } else {
            state.copy(phase = TeamPhase.FINAL)
        }

    fun afterReview(state: TeamTaskState, notes: String): TeamTaskState =
        state.copy(phase = TeamPhase.FINAL, reviewed = true, reviewNotes = notes.trim().take(NOTES_MAX).ifBlank { null })

    fun afterFinal(state: TeamTaskState, answerId: Uuid?): TeamTaskState =
        state.copy(phase = TeamPhase.DONE, answerId = answerId?.toString())

    /** The owner's message while the team waits (or was paused by it): carry on, with more turns. */
    fun ownerAnswered(state: TeamTaskState): TeamTaskState {
        if (state.phase != TeamPhase.ASK_OWNER) return state
        val back = (state.resumeTo ?: TeamPhase.CHECK).let { if (it == TeamPhase.PLANNING && state.items.isNotEmpty()) TeamPhase.RUNNING else it }
        val extra = if (state.question == OUT_OF_TURNS || state.turnsUsed >= state.turnCap) OWNER_EXTRA_TURNS else 0
        return state.copy(
            phase = back,
            question = null,
            resumeTo = null,
            stalls = 0,
            turnCap = maxOf(state.turnCap, state.turnsUsed) + extra,
        )
    }

    /**
     * An unaddressed owner message during [state]: true when it may be chat rather than task
     * input, so the room asks "Part of the task, or just chat?" before anyone answers. False when
     * the team asked him something (his message is the answer) or no task is going. "lol nice"
     * used to carry the task on as if it were his answer.
     */
    fun holdsAsChatOrTask(state: TeamTaskState?, text: String = ""): Boolean =
        state != null && state.active && !(state.phase == TeamPhase.ASK_OWNER && state.question != null) && !isCarryOn(text)

    /** "Carry on" (the task card's button sends it) or the same said by hand: plainly task input. */
    fun isCarryOn(text: String): Boolean =
        text.trim().trimEnd('.', '!', '…').lowercase() in CARRY_ON

    /** The owner's new message arrived mid-task: pause where it is; that message carries it on. */
    fun pausedByOwner(state: TeamTaskState): TeamTaskState =
        if (!state.active || state.phase == TeamPhase.ASK_OWNER) state
        else state.copy(phase = TeamPhase.ASK_OWNER, resumeTo = state.phase, question = null)

    private fun blockedQuestion(rows: List<RoomTaskEntity>): String {
        val blocked = rows.filter { it.status == RoomTaskEntity.Status.BLOCKED.wire }
        if (blocked.isEmpty()) return STUCK
        return blocked.joinToString("; ") { row ->
            "#${shortId(row.id)} ${row.title.take(60)}: ${row.blockedOn?.take(100) ?: "blocked"}"
        }
    }

    /** The task's items as the cues show them. */
    fun renderBoard(state: TeamTaskState, board: List<RoomTaskEntity>, names: Map<Uuid, String>): String {
        val rows = rows(state, board)
        if (rows.isEmpty()) return "(no items yet)"
        return rows.joinToString("\n") { row ->
            val item = state.items[row.id]
            val who = item?.assignee?.let(::parse)?.let { names[it] } ?: "unassigned"
            buildString {
                append("#").append(shortId(row.id)).append(' ').append(row.status)
                if (row.status == RoomTaskEntity.Status.DONE.wire) append(" ✓")
                append(" \"").append(row.title.take(TITLE_SHOWN)).append("\" (").append(item?.kind ?: TeamItem.KIND_READ).append(") — ").append(who)
                val note = when (row.status) {
                    RoomTaskEntity.Status.DONE.wire -> row.result
                    RoomTaskEntity.Status.BLOCKED.wire -> row.blockedOn
                    else -> null
                }?.trim()?.takeIf { it.isNotEmpty() }
                if (note != null) append(": ").append(note.take(NOTE_SHOWN))
                val proofs = item?.evidence?.size ?: 0
                if (row.status == RoomTaskEntity.Status.DONE.wire) append(if (proofs > 0) " [$proofs proof${if (proofs > 1) "s" else ""}]" else " [no proof]")
            }
        }
    }

    /** The cue for the lead's planning turn. */
    fun planCue(state: TeamTaskState, owner: String, team: List<Pair<String, String>>): String = buildString {
        append("## Team task: plan (you lead)\n")
        append("Goal: \"").append(state.goal).append("\"\n")
        append("Team: ").append(team.joinToString(", ") { (name, role) -> if (role.isBlank()) name else "$name ($role)" }).append(" (you may assign yourself)\n")
        append("Make the plan with one call: room_task action=plan, items=[{title, assignee, goal, done_when, kind}].\n")
        append("- 1-$MAX_ITEMS items, each one person's job. kind=read: looks things up, changes nothing. kind=act: touches the phone, Termux, messages, files or anything outside.\n")
        append("- done_when must be checkable from a tool result.\n")
        append("- Only if you cannot plan without $owner's answer: skip the plan and write @$owner with one question.\n")
        append("Then one line in chat saying who does what. No banter.")
    }

    fun workerCue(state: TeamTaskState, row: RoomTaskEntity, board: String): String {
        val item = state.items[row.id]
        val act = item?.kind == TeamItem.KIND_ACT
        return buildString {
            append("## Team task: your item #").append(shortId(row.id)).append('\n')
            append(row.title).append('\n')
            if (!item?.goal.isNullOrBlank()) append("Goal: ").append(item!!.goal).append('\n')
            if (!item?.doneWhen.isNullOrBlank()) append("Done when: ").append(item!!.doneWhen).append('\n')
            append(
                if (act) {
                    "You hold the phone for this item; nobody else uses it until you finish. Do only what this item needs.\n"
                } else {
                    "Read only: do not change anything.\n"
                }
            )
            append("Board:\n").append(board).append('\n')
            append("Do it with your tools. Then call room_task action=complete, task_id=").append(shortId(row.id))
            append(", result=<the facts, max 600 chars>, evidence=[ids of the tool calls that show it]. ")
            append("If you are stuck, call room_task action=block with what you need.\n")
            append("In chat: one status line. Do not paste the result.")
        }
    }

    fun checkCue(state: TeamTaskState, board: String, owner: String): String = buildString {
        append("## Team task: check (you lead)\n")
        append("Goal: \"").append(state.goal).append("\"\n")
        append("Board:\n").append(board).append('\n')
        append("Work turns used ").append(state.turnsUsed).append(" of ").append(state.turnCap)
        append("; replans left ").append(state.replansLeft).append(".\n")
        append("Pick one:\n")
        append("- every done_when is met: answer DONE\n")
        if (state.replansLeft > 0) {
            append("- something stalled and you can fix it: room_task action=plan with only the changed or new items\n")
        }
        append("- only $owner can unblock it: write @$owner and one precise question.\n")
        append("One line, no banter.")
    }

    fun reviewCue(board: String): String = buildString {
        append("## Team task: review\n")
        append("Check the work; do not redo it.\n")
        append("Board:\n").append(board).append('\n')
        append("For each done item: does the result meet its done_when, and does it have proof? ")
        append("Answer with at most 5 lines: \"#id ok\" or \"#id problem: <why>\". If all is fine, answer: ALL OK")
    }

    fun finalCue(state: TeamTaskState, board: String): String = buildString {
        append("## Team task: final answer (you lead)\n")
        append("Goal: \"").append(state.goal).append("\"\n")
        append("Board:\n").append(board).append('\n')
        state.reviewNotes?.let { append("Review notes:\n").append(it).append('\n') }
        append("Write the answer as your reply: lead with the answer; then what was done; then what is still open. ")
        append("Cite the board item behind every fact as [#id]. Mark any fact without an item as (unverified). ")
        append("Add nothing that is not on the board. ").append(RoomPreamble.MUST_ANSWER)
    }

    /** How well each item the answer cites is backed. */
    fun proofs(answer: String, state: TeamTaskState, board: List<RoomTaskEntity>, names: Map<Uuid, String>): List<TeamProof> {
        val rows = rows(state, board)
        val cited = REF.findAll(answer).map { it.groupValues[1].lowercase() }.distinct().toList()
        return cited.map { ref ->
            val row = rows.firstOrNull { shortId(it.id).startsWith(ref) || it.id.replace("-", "").startsWith(ref) }
            if (row == null) {
                TeamProof(ref, "", null, TeamProof.Verdict.UNKNOWN, emptyList())
            } else {
                val item = state.items[row.id]
                val by = item?.assignee?.let(::parse)?.let { names[it] }
                val verdict = when {
                    row.status != RoomTaskEntity.Status.DONE.wire -> TeamProof.Verdict.NOT_DONE
                    item?.evidence.isNullOrEmpty() -> TeamProof.Verdict.UNVERIFIED
                    else -> TeamProof.Verdict.VERIFIED
                }
                TeamProof(shortId(row.id), row.title, by, verdict, item?.proofTools.orEmpty())
            }
        }
    }

    private fun parse(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (notAnId: IllegalArgumentException) {
        null
    }

    const val NO_PLAN = "The lead could not make a plan. What should the team do?"
    const val OUT_OF_TURNS = "The team used its turns. Carry on?"
    const val STUCK = "The team is stuck. How should it go on?"
    private const val GOAL_MAX = 300
    private const val NOTES_MAX = 600
    private const val TITLE_SHOWN = 80
    private const val NOTE_SHOWN = 160
}

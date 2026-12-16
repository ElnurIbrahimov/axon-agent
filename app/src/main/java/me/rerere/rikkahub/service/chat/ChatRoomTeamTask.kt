package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.TeamProofItem
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.room.HopDetection
import me.rerere.rikkahub.room.ROOM_TOOL_NAMES
import me.rerere.rikkahub.room.RoomHop
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMention
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.RoundPhase
import me.rerere.rikkahub.room.TeamPhase
import me.rerere.rikkahub.room.TeamStep
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.room.TurnOutcome
import me.rerere.rikkahub.room.WakeReason
import me.rerere.rikkahub.room.RoomDelegation
import me.rerere.rikkahub.subagent.CrewSeats
import me.rerere.rikkahub.subagent.SubAgentDefaults
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentOverlay
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentStatus
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.datetime.toInstant
import kotlin.uuid.Uuid

/**
 * Runs a crew task ([RoomTaskFlow] decides, this does): each step is a short parallel round of the
 * members it needs, with no hand-offs. The owner's new message pauses the task at the next step
 * and then carries it on; Stop ends it.
 *
 * B7 (hybrid): a read item assigned to one of the lead's seats runs as that crew member's helper (a
 * background run in its own chat, joined before the step's attended turns), its board row claimed
 * for the run before it starts; everything else is an attended turn, with approvals
 * ([RoomTaskFlow.runsAsHelper]). In a one-to-one chat with a lead (B7 §2.3) the chat stays a 1:1:
 * every visible turn is the lead's, and its seats work as helpers (the review too).
 */
internal class ChatRoomTeamTask(private val engine: RoomHost, private val rooms: ChatRoomOrchestrator) {

    private val running: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    private val pausedByOwner: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** Rooms whose running task he let go past today's limit ("Carry on anyway"). */
    private val waived: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** He let this room's running task spend past today's limit: its members' helpers may start too. */
    fun budgetWaived(conversationId: Uuid): Boolean = conversationId in waived

    /** The owner sent a message: a running task stops after this step. */
    fun onOwnerMessage(conversationId: Uuid) {
        if (conversationId in running) pausedByOwner += conversationId
    }

    /** The owner ended the task from its card. */
    suspend fun cancel(conversationId: Uuid) {
        val store = store() ?: return
        val task = engine.getConversationFlow(conversationId).value.roomConfig.teamTask ?: return
        dropOpenItems(store, conversationId.toString(), task)
        setTeam(conversationId) { it.copy(phase = TeamPhase.CANCELLED, question = null, chatOrTask = null) }
        engine.persistLiveState(conversationId)
    }

    /**
     * His answer to "Part of the task, or just chat?" for the message the paused task held back
     * ([TeamTaskState.chatOrTask]). Part of the task: the task carries on with it. Just chat: the
     * room answers it as an ordinary message and the task stays paused. Runs inside the room's
     * job. False when there is no such question, or a newer message of his came since.
     */
    suspend fun answerChatOrTask(conversationId: Uuid, partOfTask: Boolean): Boolean {
        val conversation = engine.getConversationFlow(conversationId).value
        val task = conversation.roomConfig.teamTask ?: return false
        val held = task.chatOrTask ?: return false
        setTeam(conversationId) { it.copy(chatOrTask = null) }
        val newest = conversation.currentMessages.lastOrNull { RoomProjection.isOwnerTurn(it) }
        if (newest?.id?.toString() != held || !task.active) {
            engine.persistLiveState(conversationId)
            return false
        }
        val host = conversation.roomHostId ?: conversation.assistantId
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        val names = settings.assistants.associate { it.id to it.name }
        val roster = me.rerere.rikkahub.room.RoomScheduler.members(
            host,
            me.rerere.rikkahub.room.RoomScheduler.pruneMembers(host, conversation.participants, names),
        )
        if (partOfTask) {
            val store = store() ?: return false
            setTeam(conversationId) { RoomTaskFlow.ownerAnswered(it) }
            drive(conversationId, host, roster, names, settings, store, waiveBudget = false)
        } else {
            rooms.roomParallel.run(conversationId, engine.getConversationFlow(conversationId).value, host, roster, names, settings)
        }
        return true
    }

    /**
     * Starts the task the newest owner message asks for ("Team task: …"), or carries on the
     * room's active task with that message. False: this message is not about a team task.
     */
    suspend fun runIfTeamTask(
        conversationId: Uuid,
        conversation: Conversation,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
    ): Boolean {
        val lastUser = me.rerere.rikkahub.room.RoomAside.lastUser(conversation.currentMessages) ?: return false
        if (!RoomProjection.isOwnerTurn(lastUser)) return false
        // A whisper is a private word with one member, never the team's work.
        if (RoomProjection.whisperFor(lastUser, host) != null) return false
        val store = store() ?: return false
        val current = conversation.roomConfig.teamTask
        val text = lastUser.toText()
        val goal = RoomTaskFlow.goalOf(text)
        // A one-to-one chat (B7 §2.3): only its own assistant takes turns there.
        val oneToOne = !conversation.roomMode.isRoom
        // "Carry on" past today's limit: this run is allowed to spend.
        val waiveBudget = goal == null && current?.phase == TeamPhase.ASK_OWNER && current.question == BUDGET
        when {
            // A talk-only crew chat never starts a crew task (B7 §2.2): the message is answered as
            // talk (the composer said so before he sent it). A task already running finishes.
            goal != null && !oneToOne && conversation.roomConfig.kindOf() == RoomKind.SOCIAL -> return false
            goal != null -> {
                // A new task replaces one still open; its unfinished items leave the board.
                if (current != null && current.active) dropOpenItems(store, conversationId.toString(), current)
                val named = RoomMention.parse(text, roster, names)
                val lead = if (oneToOne) host else named.singleOrNull() ?: host
                val id = Uuid.random().toString().replace("-", "").take(12)
                setTeamState(conversationId, RoomTaskFlow.start(goal, lead, id, System.currentTimeMillis()))
            }
            current != null && current.active -> {
                // A newer message replaces any question still open about an older one.
                if (current.chatOrTask != null) setTeam(conversationId) { it.copy(chatOrTask = null) }
                // A message to one agent (@Rex, or a reply to Rex) is its own round; the task waits.
                val addressed = RoomMention.parse(text, roster, names).isNotEmpty() ||
                    lastUser.annotations.any {
                        it is UIMessageAnnotation.RoomTurn && (it.reason == RoomProjection.REPLY_REASON || it.reason == RoomProjection.WHISPER_REASON)
                    }
                if (addressed) return false
                if (RoomTaskFlow.holdsAsChatOrTask(current, text)) {
                    // A one-to-one chat has no task card to ask "Part of the task, or just chat?"
                    // on: his message gets an ordinary answer, and the task waits for "Carry on".
                    if (oneToOne) return false
                    // The team did not ask him anything: this may be chat ("lol nice") rather than
                    // task input. Nobody answers until he says which (answerChatOrTask).
                    setTeam(conversationId) { it.copy(chatOrTask = lastUser.id.toString()) }
                    engine.persistLiveState(conversationId)
                    Log.i(TAG, "team task: asking whether the owner's message is part of the task")
                    return true
                }
                setTeam(conversationId) { RoomTaskFlow.ownerAnswered(it) }
            }
            else -> return false
        }
        drive(conversationId, host, roster, names, settings, store, waiveBudget)
        return true
    }

    private suspend fun drive(
        conversationId: Uuid,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        store: RoomTaskStore,
        waiveBudget: Boolean,
    ) {
        val cid = conversationId.toString()
        val owner = me.rerere.rikkahub.room.RoomOwnerName.label(rooms.ownerName(settings))
        val roles = settings.assistants.associate { it.id to it.roomRole }
        val oneToOne = !engine.getConversationFlow(conversationId).value.roomMode.isRoom
        val speakers = LinkedHashSet<Uuid>()
        running += conversationId
        pausedByOwner -= conversationId
        if (waiveBudget) waived += conversationId
        var stopped = false
        try {
            while (true) {
                val state = team(conversationId) ?: break
                if (!state.active) break
                if (pausedByOwner.remove(conversationId) || ownerWaiting(conversationId)) {
                    setTeam(conversationId) { RoomTaskFlow.pausedByOwner(it) }
                    break
                }
                val board = store.read(cid)
                val step = RoomTaskFlow.next(state, board, roster, reviewers = if (oneToOne) helperReviewers(settings, state, roster) else roster)
                if (step == TeamStep.Wait || step == TeamStep.Finished) break
                // A one-to-one chat has no crew daily limit; the helper budget still applies (B7 §2.3).
                if (!waiveBudget && !oneToOne && engine.getConversationFlow(conversationId).value.roomConfig.overBudget(LocalDate.now().toString())) {
                    setTeam(conversationId) { it.copy(phase = TeamPhase.ASK_OWNER, resumeTo = it.phase, question = BUDGET) }
                    break
                }
                if (step is TeamStep.Lead && step.phase == TeamPhase.FINAL) validateEvidence(conversationId, store)
                val boardText = RoomTaskFlow.renderBoard(team(conversationId) ?: state, store.read(cid), names)
                val seats = seatsOf(settings, state.lead)
                when (step) {
                    TeamStep.Wait, TeamStep.Finished -> break
                    is TeamStep.Lead -> {
                        val itemsBefore = state.items.size
                        val replansBefore = state.replansLeft
                        val (reason, cue) = when (step.phase) {
                            TeamPhase.PLANNING -> WakeReason.TASK_PLAN to RoomTaskFlow.planCue(
                                state,
                                owner,
                                roster.map { names[it].orEmpty() to roleLine(roles[it].orEmpty(), seats[it.toString()]) },
                                leadTakesActs = oneToOne,
                            )
                            TeamPhase.CHECK -> WakeReason.TASK_CHECK to RoomTaskFlow.checkCue(state, boardText, owner)
                            else -> WakeReason.TASK_FINAL to RoomTaskFlow.finalCue(state, boardText)
                        }
                        val result = runOne(conversationId, host, roster, names, settings, step.member, reason, cue) ?: continue
                        if (result.outcome == TurnOutcome.Spoke || result.outcome == TurnOutcome.Duplicate) speakers += step.member
                        val answered = result.outcome == TurnOutcome.Spoke || result.outcome == TurnOutcome.Duplicate
                        if (!answered && (step.phase == TeamPhase.FINAL || result.outcome !is TurnOutcome.Passed)) {
                            val question = if (result.outcome == TurnOutcome.Parked) approvalWaits(names[step.member]) else cannotGoOn(names[step.member])
                            setTeam(conversationId) {
                                // A plan the lead made before it stopped stands.
                                val back = if (step.phase == TeamPhase.PLANNING && it.items.isNotEmpty()) TeamPhase.RUNNING else step.phase
                                it.copy(phase = TeamPhase.ASK_OWNER, resumeTo = back, question = question)
                            }
                            break
                        }
                        val question = (RoomHop.detect(result.text, step.member, roster, names, owner) as? HopDetection.NeedsOwner)?.question
                        when (step.phase) {
                            TeamPhase.PLANNING -> setTeam(conversationId) { RoomTaskFlow.afterPlan(it, question) }
                            TeamPhase.CHECK -> {
                                val after = store.read(cid)
                                setTeam(conversationId) {
                                    RoomTaskFlow.afterCheck(
                                        state = it,
                                        board = after,
                                        members = roster,
                                        text = result.text,
                                        question = question,
                                        replanned = it.replansLeft < replansBefore || it.items.size > itemsBefore,
                                        // The lead's check is a turn too.
                                        checked = true,
                                    )
                                }
                            }
                            else -> {
                                val after = store.read(cid)
                                val finalState = team(conversationId) ?: break
                                val proofs = RoomTaskFlow.proofs(result.text, finalState, after, names)
                                result.messageId?.let { answer ->
                                    engine.updateConversationState(conversationId) { conv ->
                                        conv.updateRoomMessage(answer) { message ->
                                            message.copy(
                                                annotations = message.annotations.filterNot { it is UIMessageAnnotation.TeamReport } +
                                                    UIMessageAnnotation.TeamReport(
                                                        taskId = finalState.id,
                                                        goal = finalState.goal,
                                                        proofs = proofs.map { p ->
                                                            TeamProofItem(p.ref, p.title, p.by, p.verdict.name.lowercase(), p.tools)
                                                        },
                                                    ),
                                            )
                                        }
                                    }
                                }
                                setTeam(conversationId) { RoomTaskFlow.afterFinal(it, result.messageId) }
                            }
                        }
                    }
                    is TeamStep.Work -> {
                        val rows = board.associateBy { it.id }
                        val doneBefore = RoomTaskFlow.rows(state, board).count { it.status == RoomTaskEntity.Status.DONE.wire }
                        val workers = LinkedHashMap<String, Uuid>()
                        // Items that cannot start, and why. Busy is not one of them: a worker busy
                        // with another item of this batch (that item runs in the next batch), or a
                        // run still working on it (its result settles the item).
                        val unstartable = LinkedHashMap<String, String>()
                        val present = ownerPresent(conversationId)
                        val helperRows = mutableListOf<RoomTaskEntity>()
                        val attended = mutableListOf<String>()
                        for (itemId in step.items) {
                            val row = rows[itemId]
                            when {
                                row == null -> unstartable[itemId] = ROW_GONE
                                row.runId != null -> Unit
                                RoomTaskFlow.runsAsHelper(state, itemId, seats.keys, present) -> helperRows += row
                                else -> attended += itemId
                            }
                        }
                        // Helpers first: one foreground team, joined before the attended turns.
                        val helpers = runHelpers(conversationId, state, helperRows, boardText, seats, store, waiveBudget)
                        // A helper that could not start runs attended in this same step: never a silent skip.
                        attended += helpers.refused.map { it.id }
                        val attendedRows = if (helpers.refused.isEmpty()) rows else store.read(cid).associateBy { it.id }
                        // In a one-to-one chat every visible turn is the lead's (B7 §2.3).
                        val attendedRoster = if (oneToOne) listOfNotNull(parseId(state.lead)) else roster
                        val runs = attended.mapNotNull { itemId ->
                            val row = attendedRows[itemId] ?: run {
                                unstartable[itemId] = ROW_GONE
                                return@mapNotNull null
                            }
                            var worker = RoomTaskFlow.workerOf(state, itemId, attendedRoster) ?: run {
                                if (row.runId == null) unstartable[itemId] = NO_WORKER
                                return@mapNotNull null
                            }
                            // The item is the worker's for this turn (long enough for a slow turn),
                            // so its complete goes through; a colleague already holding it does it.
                            if (row.ownerMember != worker.toString() && !store.claim(itemId, worker.toString(), TEAM_LEASE_MS)) {
                                val held = store.find(itemId)
                                worker = attendedRoster.firstOrNull { it.toString() == held?.ownerMember } ?: run {
                                    if (held?.runId == null) unstartable[itemId] = heldByNobodyHere(held?.ownerMember, names)
                                    return@mapNotNull null
                                }
                            }
                            if (worker in workers.values) return@mapNotNull null
                            workers[itemId] = worker
                            RoomEngineRun(
                                wake = RoomWake(worker, isLast = false, reason = WakeReason.TASK_WORK, addressedBy = Uuid.parse(state.lead)),
                                task = RoomTaskFlow.workerCue(state, row, boardText),
                            )
                        }
                        // An item now done in a turn is no run's any more: its proof is the turn's calls.
                        if (workers.keys.any { state.items[it]?.runId != null }) {
                            setTeam(conversationId) { now ->
                                now.copy(items = now.items.mapValues { (id, item) -> if (id in workers && item.runId != null) item.copy(runId = null) else item })
                            }
                        }
                        // An item that cannot start is blocked with why, so the check sees it and
                        // asks the owner. Skipped silently, it stayed workable and the task went
                        // round plan-check-work without a turn or a stall, for ever.
                        unstartable.forEach { (itemId, why) -> store.blockUnstartable(itemId, why) }
                        if (runs.isEmpty() && helpers.ran.isEmpty()) {
                            // A run that ended meanwhile settles its row before the step is counted.
                            reconcileRuns(store)
                            val blocked = store.read(cid)
                            setTeam(conversationId) { RoomTaskFlow.afterWork(it, blocked, doneBefore, ran = 0) }
                            continue
                        }
                        val outcome = rooms.roomParallel.runTeamStep(
                            conversationId, engine.getConversationFlow(conversationId).value, host, roster, names, settings, runs,
                        )
                        val results = outcome?.results.orEmpty()
                        results.filter { it.outcome == TurnOutcome.Spoke || it.outcome == TurnOutcome.Duplicate }.forEach { speakers += it.member }
                        // The helpers' runs write their rows back: done with the result, or blocked with why.
                        reconcileRuns(store)
                        validateEvidence(conversationId, store)
                        val after = store.read(cid)
                        // Only turns that ran count; one cut short by the owner's message is no stall.
                        // Each helper that ran is a turn too.
                        val ran = results.count { it.outcome != TurnOutcome.Stopped } + helpers.ran.size
                        val parked = results.firstOrNull { it.outcome == TurnOutcome.Parked }
                        setTeam(conversationId) { now ->
                            val worked = RoomTaskFlow.afterWork(now, after, doneBefore, ran = ran)
                            when {
                                // A worker waits on an approval: nothing else runs until the owner has seen it
                                // (the next step would close the open approval card).
                                parked != null -> worked.copy(
                                    phase = TeamPhase.ASK_OWNER,
                                    resumeTo = TeamPhase.CHECK,
                                    question = approvalWaits(names[parked.member]),
                                    stalls = now.stalls,
                                )
                                outcome?.interrupted == true -> worked.copy(stalls = now.stalls)
                                else -> worked
                            }
                        }
                    }
                    is TeamStep.Review -> {
                        if (oneToOne) {
                            // The reviewer is a seat: its review runs as a read helper (B7 §2.3).
                            val notes = reviewByHelper(conversationId, state, step.member, boardText, seats, waiveBudget)
                            setTeam(conversationId) { RoomTaskFlow.afterReview(it, notes.orEmpty()) }
                            continue
                        }
                        val result = runOne(
                            conversationId, host, roster, names, settings, step.member, WakeReason.TASK_REVIEW,
                            RoomTaskFlow.reviewCue(boardText),
                        ) ?: continue
                        if (result.outcome == TurnOutcome.Spoke || result.outcome == TurnOutcome.Duplicate) speakers += step.member
                        setTeam(conversationId) { RoomTaskFlow.afterReview(it, result.text) }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            stopped = true
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                running -= conversationId
                pausedByOwner -= conversationId
                waived -= conversationId
                // Stop ends the task; its open items leave the board.
                if (stopped) {
                    team(conversationId)?.takeIf { it.active }?.let { task ->
                        dropOpenItems(store, cid, task)
                        setTeam(conversationId) { it.copy(phase = TeamPhase.CANCELLED, question = null) }
                    }
                }
                rooms.updateRoomPresence(conversationId) { it.copy(phase = RoundPhase.ENDED) }
                // Minutes are a room's; a one-to-one chat keeps none.
                if (!oneToOne) rooms.launchRoomMinutes(conversationId)
                rooms.roomRoundFinished(
                    conversationId = conversationId,
                    hostId = host,
                    speakers = speakers.toList(),
                    names = names,
                )
                Log.i(TAG, "team task: phase=${team(conversationId)?.phase}, speakers=${speakers.size}, stopped=$stopped")
            }
        }
    }

    /** One member's step; null when the owner's message interrupted it (the loop then pauses). */
    private suspend fun runOne(
        conversationId: Uuid,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        member: Uuid,
        reason: WakeReason,
        cue: String,
    ): me.rerere.rikkahub.room.MemberTurnResult? {
        val state = team(conversationId)
        val outcome = rooms.roomParallel.runTeamStep(
            conversationId,
            engine.getConversationFlow(conversationId).value,
            host,
            roster,
            names,
            settings,
            listOf(
                RoomEngineRun(
                    wake = RoomWake(member, isLast = false, reason = reason, addressedBy = state?.lead?.let(::parseId)?.takeIf { it != member }),
                    task = cue,
                )
            ),
        ) ?: return null
        if (outcome.interrupted && outcome.results.none { it.member == member }) {
            pausedByOwner += conversationId
            return null
        }
        return outcome.results.firstOrNull { it.member == member }
    }

    /**
     * Every finished item keeps only real proof: tool calls its worker made during this task
     * (the ones it cited when they are real, else every call it made). Room tools, denied and
     * unfinished calls are no proof, and an id a model made up is dropped.
     */
    private suspend fun validateEvidence(conversationId: Uuid, store: RoomTaskStore) {
        val board = store.read(conversationId.toString()).associateBy { it.id }
        // A helper item's proof is what its run did, read from the run's own chat (B7 §5.1).
        val runProof = team(conversationId)?.items.orEmpty().mapNotNull { (itemId, item) ->
            item.runId?.let { runId -> runEvidence(runId)?.let { itemId to it } }
        }.toMap()
        engine.updateConversationState(conversationId) { conv ->
            val task = conv.roomConfig.teamTask ?: return@updateConversationState conv
            val since = task.startedAtMs
            val messages = conv.currentMessages.filter { message ->
                message.role == MessageRole.ASSISTANT &&
                    message.createdAt.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault()).toEpochMilliseconds() >= since - CLOCK_SLACK_MS
            }
            val items = task.items.mapValues { (itemId, item) ->
                val row = board[itemId] ?: return@mapValues item
                // A helper's item: proof from its run; none known here (yet) keeps what it has.
                if (item.runId != null) {
                    return@mapValues runProof[itemId]?.let { (tools, citesUnread) ->
                        RoomTaskFlow.withRunProof(item, row.status == RoomTaskEntity.Status.DONE.wire, tools, citesUnread)
                    } ?: item
                }
                val worker = row.ownerMember ?: item.assignee
                val calls = messages
                    .filter { (it.speakerId?.toString() ?: task.lead) == worker }
                    .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                    .filter { it.isExecuted && it.toolName !in ROOM_TOOL_NAMES && it.approvalState !is ToolApprovalState.Denied }
                if (row.status != RoomTaskEntity.Status.DONE.wire) return@mapValues item.copy(evidence = item.evidence.filter { id -> calls.any { it.toolCallId == id } })
                val cited = item.evidence.filter { id -> calls.any { it.toolCallId == id } }
                val proof = cited.ifEmpty { calls.map { it.toolCallId } }.distinct().take(EVIDENCE_MAX)
                item.copy(evidence = proof, proofTools = calls.filter { it.toolCallId in proof }.map { it.toolName }.distinct())
            }
            conv.copy(roomConfig = conv.roomConfig.copy(teamTask = task.copy(items = items)))
        }
    }

    /** What a step's helpers did: the items they ran, and those that could not start (they run attended). */
    private class HelperStep(val ran: List<String>, val refused: List<RoomTaskEntity>)

    /**
     * B7 §5.1: the step's helper items, as one foreground team of the lead's seats. Each row is
     * claimed for its run before the run starts (RoomDelegation's ordering rule: no second run for
     * it, and only this run's result settles it), with a lease that outlasts the run. A team the
     * engine refuses (budget, a cap, an unknown seat) releases every claim: those items run attended.
     */
    private suspend fun runHelpers(
        conversationId: Uuid,
        state: TeamTaskState,
        rows: List<RoomTaskEntity>,
        boardText: String,
        seats: Map<String, SubAgentProfile>,
        store: RoomTaskStore,
        waiveBudget: Boolean,
    ): HelperStep {
        if (rows.isEmpty()) return HelperStep(emptyList(), emptyList())
        val subAgents = subAgentEngine() ?: return HelperStep(emptyList(), rows)
        val claimed = mutableListOf<Triple<RoomTaskEntity, SubAgentProfile, String>>()
        val refused = mutableListOf<RoomTaskEntity>()
        for (row in rows) {
            val seat = state.items[row.id]?.assignee?.let { seats[it] }
            val member = seat?.linkedAssistantId?.toString()
            if (seat == null || member == null) {
                refused += row
                continue
            }
            val runId = Uuid.random().toString()
            val lease = helperTimeoutSeconds(seat) * 1000L + HELPER_LEASE_SLACK_MS
            val ok = store.claimForRun(row.id, member, runId, lease) || store.attachRunToOwnClaim(row.id, member, runId, lease)
            if (ok) claimed += Triple(row, seat, runId) else refused += row
        }
        if (claimed.isEmpty()) return HelperStep(emptyList(), refused)
        val runOf = claimed.associate { (row, _, runId) -> row.id to runId }
        setTeam(conversationId) { now ->
            now.copy(items = now.items.mapValues { (id, item) -> runOf[id]?.let { item.copy(runId = it, evidence = emptyList(), proofTools = emptyList()) } ?: item })
        }
        val result = try {
            subAgents.dispatchTeam(
                parentAssistantId = state.lead,
                parentChatId = conversationId.toString(),
                teamId = "crewtask:${state.id}:${state.turnsUsed}",
                parentToolCallId = null,
                requests = claimed.map { (row, seat, _) ->
                    SubAgentRequest(
                        task = RoomTaskFlow.helperCue(state, row, boardText),
                        agentName = seat.name.trim(),
                        runInBackground = false,
                        label = row.title.take(HELPER_LABEL_MAX),
                    )
                },
                waitAny = false,
                budgetWaived = waiveBudget,
                runIds = claimed.map { it.third },
                // "Crew task:" is his consent for the crew to work, "only when named" seats too.
                ownerConsent = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            Log.w(TAG, "crew task: the helpers could not start", failed)
            SubAgentEngine.TeamResult.Reject("failed", failed.message.orEmpty())
        }
        if (result is SubAgentEngine.TeamResult.Reject) {
            claimed.forEach { (row, _, _) -> store.release(row.id) }
            setTeam(conversationId) { now ->
                now.copy(items = now.items.mapValues { (id, item) -> if (id in runOf) item.copy(runId = null) else item })
            }
            Log.i(TAG, "crew task: helpers refused (${result.error}); their items run attended")
            return HelperStep(emptyList(), refused + claimed.map { it.first })
        }
        recordHelperResults(conversationId, state, claimed.map { it.third })
        return HelperStep(claimed.map { it.first.id }, refused)
    }

    /**
     * C1 (B7 fix round): the helpers' words reach this chat through the board (its rows' results,
     * the cues built from them, the review notes), where the outside-text checks never looked. A
     * hidden record of them goes into the chat: their results as sub-agent report parts, which the
     * checks read as outside text (ShellRisk), so every later grant pause, YOLO's tripwire and the
     * next helper's shell see them. "I trust this chat" clears it like any outside text. Hidden in
     * the chat, never a round's start (RoomAside.opensRound) nor his turn's (ShellRisk.turnStart).
     */
    private fun recordHelperResults(conversationId: Uuid, state: TeamTaskState, runIds: List<String>) {
        val registry = registry() ?: return
        val parts = runIds.mapNotNull { registry.get(it) }.map { run ->
            UIMessagePart.SubAgentResult(
                runId = run.id,
                label = run.label,
                status = run.status.name,
                result = run.result?.takeIf { it.isNotBlank() && !run.noResult },
                error = run.error?.takeIf { it.isNotBlank() },
                requester = state.lead,
            )
        }
        if (parts.isEmpty()) return
        val record = UIMessage(
            role = MessageRole.USER,
            parts = parts,
            appOrigin = me.rerere.rikkahub.data.ai.tools.CrewNotes.CREW_RESULTS_ORIGIN,
        )
        engine.updateConversationState(conversationId) { it.copy(messageNodes = it.messageNodes + record.toMessageNode()) }
    }

    /**
     * B7 §2.3: in a one-to-one chat the reviewer is a seat, so its review runs as a read helper. Its
     * answer, or null when it could not run (the task then goes on to the answer without notes).
     */
    private suspend fun reviewByHelper(
        conversationId: Uuid,
        state: TeamTaskState,
        reviewer: Uuid,
        boardText: String,
        seats: Map<String, SubAgentProfile>,
        waiveBudget: Boolean,
    ): String? {
        val seat = seats[reviewer.toString()] ?: return null
        val subAgents = subAgentEngine() ?: return null
        val runId = Uuid.random().toString()
        val result = try {
            subAgents.dispatchTeam(
                parentAssistantId = state.lead,
                parentChatId = conversationId.toString(),
                teamId = "crewtask:${state.id}:review",
                parentToolCallId = null,
                requests = listOf(
                    SubAgentRequest(
                        task = RoomTaskFlow.reviewCue(boardText) + "\n\n" + REVIEW_AS_HELPER,
                        agentName = seat.name.trim(),
                        runInBackground = false,
                        label = REVIEW_LABEL,
                    ),
                ),
                waitAny = false,
                budgetWaived = waiveBudget,
                runIds = listOf(runId),
                ownerConsent = true,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            Log.w(TAG, "crew task: the review helper could not start", failed)
            return null
        }
        if (result is SubAgentEngine.TeamResult.Reject) return null
        // Its notes reach the answer's cue: outside text, like any helper's words (C1).
        recordHelperResults(conversationId, state, listOf(runId))
        val run = registry()?.get(runId) ?: return null
        return run.result?.takeIf { run.status == SubAgentStatus.SUCCEEDED }
    }

    /**
     * Who may review a 1:1 task (a helper review runs under the task's consent): the roster, less
     * the seats he keeps to himself ("only when named") that the goal does not name (B7 fix round).
     */
    private fun helperReviewers(settings: Settings, state: TeamTaskState, roster: List<Uuid>): List<Uuid> {
        val seats = seatsOf(settings, state.lead)
        return roster.filter { member ->
            val seat = seats[member.toString()] ?: return@filter true
            seat.autoDelegate || RoomMention.namesLoosely(state.goal, seat.name)
        }
    }

    /**
     * A 1:1 crew task whose lead has no working seat left (all turned off or gone): it can never go
     * on, so it ends, its open items leave the board, and the chat says so in one plain line.
     * False when the chat has no active task.
     */
    suspend fun endForNoCrew(conversationId: Uuid, leadName: String): Boolean {
        val task = team(conversationId)?.takeIf { it.active } ?: return false
        store()?.let { dropOpenItems(it, conversationId.toString(), task) }
        val notice = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(noCrewNotice(leadName))),
        )
        engine.updateConversationState(conversationId) { conv ->
            val ended = conv.roomConfig.teamTask?.copy(phase = TeamPhase.CANCELLED, question = null, chatOrTask = null)
            conv.copy(roomConfig = conv.roomConfig.copy(teamTask = ended), messageNodes = conv.messageNodes + notice.toMessageNode())
        }
        engine.persistLiveState(conversationId)
        Log.i(TAG, "crew task: ended, no working seat left")
        return true
    }

    private fun noCrewNotice(leadName: String): String =
        "The crew task ended: ${leadName.ifBlank { "this assistant" }} has no crew members left to work on it."

    /** Finished helper runs write their rows back, as the round controller's reconcile does. */
    private suspend fun reconcileRuns(store: RoomTaskStore) {
        val registry = registry() ?: return
        val settled = RoomDelegation(store).reconcile { runId -> RoomDelegation.outcomeOf(registry.get(runId)) }
        if (settled > 0) Log.i(TAG, "crew task: $settled item(s) settled from helper runs")
    }

    /** What helper run [runId] did: the tools it ran and whether it cites sources it never opened; null when it is not known here. */
    private suspend fun runEvidence(runId: String): Pair<List<String>, Boolean>? {
        val run = registry()?.get(runId) ?: return null
        val subAgents = subAgentEngine() ?: return null
        val evidence = subAgents.evidenceFor(run)
        return evidence.toolsUsed to evidence.citesUnread(run.result?.takeIf { !run.noResult })
    }

    /** The lead's working seats, by their crew member's id (B7 §5.2 rule 3). */
    private fun seatsOf(settings: Settings, lead: String): Map<String, SubAgentProfile> {
        val leadAssistant = settings.assistants.firstOrNull { it.id.toString() == lead } ?: return emptyMap()
        return CrewSeats.working(leadAssistant, settings.assistants).associateBy { it.linkedAssistantId.toString() }
    }

    /** A member's line in the plan cue: its role, and for a seat he keeps to himself, that it works only when named. */
    private fun roleLine(role: String, seat: SubAgentProfile?): String =
        listOfNotNull(role.takeIf { it.isNotBlank() }, ONLY_IF_NAMED.takeIf { seat != null && !seat.autoDelegate }).joinToString("; ")

    /** How long a seat's helper may work, as its plan will fix it (SubAgentOverlay.limit). */
    private fun helperTimeoutSeconds(seat: SubAgentProfile): Int = SubAgentOverlay.limit(
        SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
        SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
        seat.timeoutSeconds,
        SubAgentDefaults.MAX_TIMEOUT_SECONDS,
    )

    /**
     * B7 §5.2 rules 4-5: the owner is there for this turn, so its helpers may run: not someone
     * else's chat, not a turn the app wrote, not an unattended run.
     */
    private suspend fun ownerPresent(conversationId: Uuid): Boolean =
        !me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId) &&
            !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inAppTurn(conversationId) &&
            !(
                me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) &&
                    me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId)
                )

    private fun subAgentEngine(): SubAgentEngine? = try {
        org.koin.java.KoinJavaComponent.getKoin().get<SubAgentEngine>()
    } catch (missing: Exception) {
        Log.w(TAG, "sub-agent engine unavailable", missing)
        null
    }

    private fun registry(): SubAgentRegistry? = try {
        org.koin.java.KoinJavaComponent.getKoin().get<SubAgentRegistry>()
    } catch (missing: Exception) {
        Log.w(TAG, "sub-agent registry unavailable", missing)
        null
    }

    /** An owner message waits in the queue (sent while the task ran). */
    private fun ownerWaiting(conversationId: Uuid): Boolean =
        engine.ownerMessageQueued(conversationId)

    private suspend fun dropOpenItems(store: RoomTaskStore, conversationId: String, task: TeamTaskState) {
        store.read(conversationId).filter { row ->
            row.id in task.items &&
                row.status != RoomTaskEntity.Status.DONE.wire &&
                row.status != RoomTaskEntity.Status.DROPPED.wire
        }.forEach { store.drop(it.id) }
    }

    private fun team(conversationId: Uuid): TeamTaskState? =
        engine.getConversationFlow(conversationId).value.roomConfig.teamTask

    private fun setTeamState(conversationId: Uuid, state: TeamTaskState) {
        engine.updateConversationState(conversationId) { conv ->
            conv.copy(roomConfig = conv.roomConfig.copy(teamTask = state))
        }
    }

    private fun setTeam(conversationId: Uuid, transform: (TeamTaskState) -> TeamTaskState) {
        engine.updateConversationState(conversationId) { conv ->
            val task = conv.roomConfig.teamTask ?: return@updateConversationState conv
            conv.copy(roomConfig = conv.roomConfig.copy(teamTask = transform(task)))
        }
    }

    private fun store(): RoomTaskStore? = try {
        org.koin.java.KoinJavaComponent.getKoin().get<RoomTaskStore>()
    } catch (missing: Exception) {
        Log.w(TAG, "room task store unavailable", missing)
        null
    }

    private fun parseId(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (notAnId: IllegalArgumentException) {
        null
    }

    private fun cannotGoOn(name: String?): String = "${name ?: "The lead"} could not go on. Carry on?"

    /** Why an item held by someone not in the room cannot start. */
    private fun heldByNobodyHere(holder: String?, names: Map<Uuid, String>): String {
        val name = holder?.let(::parseId)?.let { names[it] }?.takeIf { it.isNotBlank() }
        return when {
            name != null -> "held by $name, who is not in this room any more"
            holder != null -> "held by someone who is not in this room any more"
            else -> "it could not be claimed"
        }
    }

    private fun approvalWaits(name: String?): String =
        "${name ?: "An agent"} is waiting for your OK. Approve or deny it, then carry on."

    private companion object {
        const val TAG = "ChatRoomTeamTask"
        const val BUDGET = "Today's room budget is used up. Carry on anyway?"
        const val ROW_GONE = "its board item is gone"
        const val NO_WORKER = "nobody in this room can take it"
        const val EVIDENCE_MAX = 8
        const val ONLY_IF_NAMED = "only if the goal names them"
        const val REVIEW_AS_HELPER = "Read only. End with that answer as your final reply."
        const val REVIEW_LABEL = "Review"
        const val HELPER_LABEL_MAX = 80

        /** A helper's board claim outlasts its run by this much (an expired lease drops the run id). */
        const val HELPER_LEASE_SLACK_MS = 120_000L

        /** A team item stays its worker's for a slow turn (the board's own lease is 10 minutes). */
        const val TEAM_LEASE_MS = 45 * 60_000L
        const val CLOCK_SLACK_MS = 5_000L
    }
}

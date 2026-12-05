package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.TeamProofItem
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.room.HopDetection
import me.rerere.rikkahub.room.ROOM_TOOL_NAMES
import me.rerere.rikkahub.room.RoomHop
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
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.datetime.toInstant
import kotlin.uuid.Uuid

/**
 * Runs a room's team task ([RoomTaskFlow] decides, this does): each step is a short parallel
 * round of the members it needs, with no hand-offs. The owner's new message pauses the task at
 * the next step and then carries it on; Stop ends it.
 */
internal class ChatRoomTeamTask(private val engine: RoomHost, private val rooms: ChatRoomOrchestrator) {

    private val running: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    private val pausedByOwner: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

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
        // "Carry on" past today's limit: this run is allowed to spend.
        val waiveBudget = goal == null && current?.phase == TeamPhase.ASK_OWNER && current.question == BUDGET
        when {
            goal != null -> {
                // A new task replaces one still open; its unfinished items leave the board.
                if (current != null && current.active) dropOpenItems(store, conversationId.toString(), current)
                val named = RoomMention.parse(text, roster, names)
                val lead = named.singleOrNull() ?: host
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
        val speakers = LinkedHashSet<Uuid>()
        running += conversationId
        pausedByOwner -= conversationId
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
                val step = RoomTaskFlow.next(state, board, roster)
                if (step == TeamStep.Wait || step == TeamStep.Finished) break
                if (!waiveBudget && engine.getConversationFlow(conversationId).value.roomConfig.overBudget(LocalDate.now().toString())) {
                    setTeam(conversationId) { it.copy(phase = TeamPhase.ASK_OWNER, resumeTo = it.phase, question = BUDGET) }
                    break
                }
                if (step is TeamStep.Lead && step.phase == TeamPhase.FINAL) validateEvidence(conversationId, store)
                val boardText = RoomTaskFlow.renderBoard(team(conversationId) ?: state, store.read(cid), names)
                when (step) {
                    TeamStep.Wait, TeamStep.Finished -> break
                    is TeamStep.Lead -> {
                        val itemsBefore = state.items.size
                        val replansBefore = state.replansLeft
                        val (reason, cue) = when (step.phase) {
                            TeamPhase.PLANNING -> WakeReason.TASK_PLAN to RoomTaskFlow.planCue(
                                state,
                                owner,
                                roster.map { names[it].orEmpty() to roles[it].orEmpty() },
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
                        val runs = step.items.mapNotNull { itemId ->
                            val row = rows[itemId] ?: return@mapNotNull null
                            var worker = RoomTaskFlow.workerOf(state, itemId, roster) ?: return@mapNotNull null
                            // The item is the worker's for this turn (long enough for a slow turn),
                            // so its complete goes through; a colleague already holding it does it.
                            if (row.ownerMember != worker.toString() && !store.claim(itemId, worker.toString(), TEAM_LEASE_MS)) {
                                worker = roster.firstOrNull { it.toString() == store.find(itemId)?.ownerMember } ?: return@mapNotNull null
                            }
                            if (worker in workers.values) return@mapNotNull null
                            workers[itemId] = worker
                            RoomEngineRun(
                                wake = RoomWake(worker, isLast = false, reason = WakeReason.TASK_WORK, addressedBy = Uuid.parse(state.lead)),
                                task = RoomTaskFlow.workerCue(state, row, boardText),
                            )
                        }
                        if (runs.isEmpty()) {
                            setTeam(conversationId) { it.copy(phase = TeamPhase.CHECK) }
                            continue
                        }
                        val outcome = rooms.roomParallel.runTeamStep(
                            conversationId, engine.getConversationFlow(conversationId).value, host, roster, names, settings, runs,
                        )
                        val results = outcome?.results.orEmpty()
                        results.filter { it.outcome == TurnOutcome.Spoke || it.outcome == TurnOutcome.Duplicate }.forEach { speakers += it.member }
                        validateEvidence(conversationId, store)
                        val after = store.read(cid)
                        // Only turns that ran count; one cut short by the owner's message is no stall.
                        val ran = results.count { it.outcome != TurnOutcome.Stopped }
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
                // Stop ends the task; its open items leave the board.
                if (stopped) {
                    team(conversationId)?.takeIf { it.active }?.let { task ->
                        dropOpenItems(store, cid, task)
                        setTeam(conversationId) { it.copy(phase = TeamPhase.CANCELLED, question = null) }
                    }
                }
                rooms.updateRoomPresence(conversationId) { it.copy(phase = RoundPhase.ENDED) }
                rooms.launchRoomMinutes(conversationId)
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
        engine.updateConversationState(conversationId) { conv ->
            val task = conv.roomConfig.teamTask ?: return@updateConversationState conv
            val since = task.startedAtMs
            val messages = conv.currentMessages.filter { message ->
                message.role == MessageRole.ASSISTANT &&
                    message.createdAt.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault()).toEpochMilliseconds() >= since - CLOCK_SLACK_MS
            }
            val items = task.items.mapValues { (itemId, item) ->
                val row = board[itemId] ?: return@mapValues item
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

    private fun approvalWaits(name: String?): String =
        "${name ?: "An agent"} is waiting for your OK. Approve or deny it, then carry on."

    private companion object {
        const val TAG = "ChatRoomTeamTask"
        const val BUDGET = "Today's room budget is used up. Carry on anyway?"
        const val EVIDENCE_MAX = 8

        /** A team item stays its worker's for a slow turn (the board's own lease is 10 minutes). */
        const val TEAM_LEASE_MS = 45 * 60_000L
        const val CLOCK_SLACK_MS = 5_000L
    }
}

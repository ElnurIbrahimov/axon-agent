package me.rerere.rikkahub.service.chat

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.data.ai.isContextLimitError
import me.rerere.rikkahub.data.ai.turnDeadlineFrom
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.removeRoomMessages
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.room.CommitDecision
import me.rerere.rikkahub.room.CommittedReply
import me.rerere.rikkahub.room.HopDetection
import me.rerere.rikkahub.room.HopRequest
import me.rerere.rikkahub.room.MemberPresence
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.MemberTurnResult
import me.rerere.rikkahub.room.RoomAddressing
import me.rerere.rikkahub.room.RoomBurst
import me.rerere.rikkahub.room.RoomCommit
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomCueExtras
import me.rerere.rikkahub.room.RoomHop
import me.rerere.rikkahub.room.RoomHopGuard
import me.rerere.rikkahub.room.RoomInTurn
import me.rerere.rikkahub.room.RoomMemberOutcome
import me.rerere.rikkahub.room.RoomMemberTurn
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomQuickModel
import me.rerere.rikkahub.room.RoomRoundEngine
import me.rerere.rikkahub.room.RoomRoundRecord
import me.rerere.rikkahub.room.RoomRouter
import me.rerere.rikkahub.room.RoomSimilarity
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.room.RoomTurnPlan
import me.rerere.rikkahub.room.RoomTurnQueue
import me.rerere.rikkahub.room.RoomVisibility
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.RoundPhase
import me.rerere.rikkahub.room.TurnOutcome
import me.rerere.rikkahub.room.WakeReason
import me.rerere.rikkahub.room.WaveInput
import me.rerere.rikkahub.room.roomMemberId
import me.rerere.rikkahub.room.roomQuickModel
import me.rerere.rikkahub.room.roomReceipts
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

/** The router's context: how many lines before his message it reads. */
private const val ROUTE_CONTEXT_MESSAGES = 6

/** The meaning-level repeat check: replies it reads at most, and how long a reply may wait for it. */
private const val SEMANTIC_MAX_CHARS = 1_200
private const val SEMANTIC_TIMEOUT_MS = 2_500L

/**
 * Every room's rounds. Whom his message is for comes from the hard rules (a whisper, a swipe
 * reply, @names, @everyone, "Hear X out", today's budget), else from one router call
 * ([RoomRouter]); then the members answer in turn through [RoomRoundEngine], one at a time: the
 * ones he addressed first, then the others, each having read what was said before it and free to
 * stay quiet with room_pass ([RoomInTurn], [RoomTurnQueue]). Each finished turn is settled (post
 * it, fold a near-copy under the reply it repeats, a room_pass or PASS into nothing or an emoji)
 * and the once-per-round work runs (title, memory, today's spend, the notification).
 */
internal class ChatRoomParallel(private val engine: RoomHost, private val rooms: ChatRoomOrchestrator) {

    private val engines = ConcurrentHashMap<Uuid, RoomRoundEngine>()
    private val pendingInterrupt: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /**
     * Rooms whose round's engine is done while its job still settles (spend, title, memory). A
     * message he sends then must not be kept as a cut-in: the next round, the one for that very
     * message, would drop its own members, and the message went unanswered.
     */
    private val settling: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    private val leftOver = ConcurrentHashMap<Uuid, List<HopRequest>>()
    private val continueGuards = me.rerere.rikkahub.room.ContinueGuards()
    private val allowOnce: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    /** Completed when the owner cuts in on the running round: nobody else starts on the old message. */
    private val cutIns = ConcurrentHashMap<Uuid, CompletableDeferred<Unit>>()

    /** The memory embedding model, for the meaning-level repeat check; null when there is none. */
    private val embeddings: me.rerere.rikkahub.data.ai.memory.EmbeddingGateway? by lazy {
        try {
            org.koin.java.KoinJavaComponent.getKoin().getOrNull<me.rerere.rikkahub.data.ai.memory.EmbeddingGateway>()
        } catch (noKoin: IllegalStateException) {
            Log.w(TAG, "room repeat check: no embedding service", noKoin)
            null
        }
    }

    /**
     * The owner sent a new message while a round runs: hand-offs, the members still waiting their
     * turn and members with nothing on screen yet are dropped.
     * [roundActive]: a round job is running but its engine has not started yet (it is still
     * preparing): the interrupt waits for it instead of being lost.
     */
    fun interrupt(conversationId: Uuid, roundActive: Boolean) {
        rooms.roomTeam.onOwnerMessage(conversationId)
        cutIns[conversationId]?.complete(Unit)
        val engine = engines[conversationId]
        if (engine != null) engine.interrupt() else if (roundActive && conversationId !in settling) pendingInterrupt += conversationId
        leftOver.remove(conversationId)
        continueGuards.drop(conversationId)
    }

    fun isRunning(conversationId: Uuid): Boolean = engines.containsKey(conversationId)

    /** The room's generation job ended: a cut-in kept for it, or its settling mark, goes with it. */
    fun jobEnded(conversationId: Uuid) {
        settling.remove(conversationId)
        pendingInterrupt.remove(conversationId)
    }

    /** "Let them continue" is on offer. */
    fun hasLeftOver(conversationId: Uuid): Boolean = leftOver[conversationId].orEmpty().isNotEmpty()

    fun takeLeftOver(conversationId: Uuid): List<HopRequest> = leftOver.remove(conversationId).orEmpty()

    fun dismissLeftOver(conversationId: Uuid) {
        leftOver.remove(conversationId)
        continueGuards.drop(conversationId)
        rooms.updateRoomPresence(conversationId) { it.copy(continueOffer = false) }
    }

    /** "Everyone, just this once": the next round ignores today's budget. */
    fun allowOnce(conversationId: Uuid) {
        allowOnce += conversationId
        rooms.updateRoomPresence(conversationId) { it.copy(budgetStop = false, allowedOnce = true) }
    }

    /**
     * Runs a round for the conversation's newest message. [pendingHops] continues hand-offs left
     * over from the last round; [forced] runs one member alone (a sum-up).
     */
    suspend fun run(
        conversationId: Uuid,
        loaded: Conversation,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        pendingHops: List<HopRequest> = emptyList(),
        forced: RoomEngineRun? = null,
    ): Boolean {
        // A room bridged to someone else's chat: the round reads the room through RoomHistory,
        // once, here (who answers, reply and Hear-out quotes, the router's recent lines): no
        // standup rounds.
        val conversation = if (me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId)) {
            me.rerere.rikkahub.room.RoomHistory.forOthersTurn(loaded)
        } else {
            loaded
        }
        val config = conversation.roomConfig
        val owner = rooms.ownerName(settings)
        // A new round of this job: his messages may cut in on it again.
        settling.remove(conversationId)
        // The round's working time counts from here, the router's read included.
        val landedAt = now()
        // An aside's line is never what a round answers (it would read as a worker's result).
        val lastUser = me.rerere.rikkahub.room.RoomAside.lastUser(conversation.currentMessages)
        // The standup answers its own (hidden) message, not the owner's last one from yesterday.
        val anchor = lastUser?.takeIf { it.appOrigin == me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN }
            ?: conversation.currentMessages.lastOrNull { RoomProjection.isOwnerTurn(it) }
        val day = LocalDate.now().toString()
        val overBudget = config.overBudget(day)
        // "Everyone, just this once" belongs to this round alone: it is taken here whether it is
        // needed or not (it used to stay until a round was over budget, so it could lift a later
        // day's cap).
        val waived = allowOnce.remove(conversationId)
        if (waived) rooms.updateRoomPresence(conversationId) { it.copy(allowedOnce = false) }
        val capReached = overBudget && !waived

        var multiAddressed = false
        // Every member who answers this message, in turn: the first runs at once, the rest one at
        // a time after it.
        val planned: List<RoomEngineRun> = when {
            forced != null -> listOf(forced)
            pendingHops.isNotEmpty() -> emptyList()
            // The morning standup: every member who speaks unasked posts a short update, in turn.
            lastUser != null && lastUser.appOrigin == me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN ->
                roster.filter { config.voiceOf(it) != me.rerere.rikkahub.room.RoomVoice.NAMED_ONLY }
                    .ifEmpty { listOf(host) }
                    .map { RoomEngineRun(RoomWake(it, isLast = false, reason = WakeReason.STANDUP)) }
            // A worker's result goes back to the member that dispatched it (the host used to take
            // every result, so a member's research landed with someone who never asked for it).
            lastUser != null && !RoomProjection.isOwnerTurn(lastUser) ->
                listOf(
                    RoomEngineRun(
                        RoomWake(roomResultRequester(lastUser, roster) ?: host, isLast = false, reason = WakeReason.CONTINUED),
                        note = me.rerere.rikkahub.room.RoomPreamble.WORKER_RESULT_NOTE.takeIf {
                            lastUser.parts.any { it is UIMessagePart.SubAgentResult }
                        },
                    ),
                )
            else -> {
                // His quick burst ("hey" … "Leoni?") is one message: his new message dropped the
                // members that had shown nothing for the earlier one, and this round answers both.
                val burst = roomBurst(conversation.currentMessages, anchor)
                if (burst.size > 1) Log.i(TAG, "room: ${burst.size} quick messages answered as one")
                val input = roomWaveInput(conversation, anchor, roster, host, names, owner, capReached, burst)
                // A message no hard rule decides: the room's router reads whom it is for.
                val routed = route(conversationId, conversation, input, burst.firstOrNull() ?: anchor, anchor?.id, host, names, settings)
                when (val plan = RoomInTurn.plan(input.copy(addressing = routed))) {
                    is RoomTurnPlan.Ack -> {
                        if (routed != null) endPresence(conversationId)
                        addHearts(conversationId, plan.heartFor, anchorId = anchor?.id)
                        return true
                    }
                    is RoomTurnPlan.Turns -> {
                        multiAddressed = plan.wakes.count { it.reason == WakeReason.MENTIONED } > 1
                        plan.wakes.mapIndexed { index, wake ->
                            RoomEngineRun(
                                wake = wake,
                                kind = RoomInTurn.kindOf(wake, first = index == 0),
                                note = when {
                                    // A reply quotes what he replied to; "Hear X out" quotes X's dissent.
                                    wake.reason == WakeReason.REPLY || wake.reason == WakeReason.HEAR_OUT ->
                                        replyNote(conversation, anchor, wake.member)
                                    // A "Decide:" message makes this @everyone turn a blind vote.
                                    wake.reason == WakeReason.EVERYONE &&
                                        me.rerere.rikkahub.room.RoomDecide.isQuestion(anchor?.toText().orEmpty()) -> me.rerere.rikkahub.room.RoomDecide.NOTE
                                    else -> null
                                },
                            )
                        }
                    }
                }
            }
        }
        if (planned.isEmpty() && pendingHops.isEmpty()) return false

        // No dead air: the room shows the round the moment the message lands, before the
        // preparation (checks, a compaction) that comes before anyone speaks. Its working time is
        // counted from when the message landed (before the router read it).
        beginPresence(
            conversationId = conversationId,
            anchorId = anchor?.id,
            working = planned.take(1).map { it.wake.member },
            capReached = capReached,
            phase = RoundPhase.WAVE,
        )
        try {
            runRound(
                conversationId, conversation, host, roster, names, settings, planned.take(1), pendingHops, anchor, capReached, day,
                team = false, waiting = planned.drop(1), multiAddressed = multiAddressed, waived = waived, startedAtMs = landedAt,
            )
        } catch (stopped: Throwable) {
            // Stopped (or broken) before the round's own clean-up could run, during the
            // preparation: the presence shown early must not stay "thinking".
            endPresence(conversationId)
            throw stopped
        }
        return true
    }

    /** The presence shown before the round's own clean-up could run ends: nobody stays "picking" or "thinking". */
    private fun endPresence(conversationId: Uuid) {
        rooms.updateRoomPresence(conversationId) { p ->
            if (!p.active) {
                p
            } else {
                p.copy(
                    phase = RoundPhase.ENDED,
                    members = p.members.mapValues { (_, m) ->
                        if (m.live || m.state == MemberState.QUEUED) m.copy(state = MemberState.STOPPED, toolName = null) else m
                    },
                )
            }
        }
    }

    /**
     * Whom his message is for when no hard rule says it ([RoomRouter]): one quick call on the
     * room's quick model (the fast model, else the host's own), booked to the room's budget. Null
     * when a hard rule decides and nothing is called. While it reads, the room shows it is picking
     * who answers; no model to ask, a failure or a timeout lets everyone answer. [before]: the
     * first message of his burst, the lines before it are what the call reads with it.
     */
    private suspend fun route(
        conversationId: Uuid,
        conversation: Conversation,
        input: WaveInput,
        before: UIMessage?,
        anchorId: Uuid?,
        host: Uuid,
        names: Map<Uuid, String>,
        settings: Settings,
    ): RoomAddressing? {
        if (!RoomRouter.decides(input)) return null
        val hostModel = conversation.roomConfig.modelOf(host)
            ?: settings.getAssistantById(host)?.chatModelId
            ?: settings.chatModelId
        val quick = roomQuickModel(settings, hostModel, RoomRouter.LIMITS)
        if (quick == null) {
            Log.i(TAG, "room router: no model to ask; everyone may answer")
            return RoomRouter.EVERYONE_MAY_ANSWER
        }
        // No dead air: the room shows it is picking who answers while the call reads his message.
        beginPresence(
            conversationId = conversationId,
            anchorId = anchorId,
            working = emptyList(),
            capReached = false,
            phase = RoundPhase.PICKING,
        )
        val routing = try {
            RoomRouter.route(
                input = input,
                recent = before?.let { recentBefore(conversation, it, host, names, input.ownerName) }.orEmpty(),
                roles = settings.assistants.associate { it.id to it.roomRole },
                timeoutMs = quick.timeoutMs,
            ) { prompt -> askRouter(conversationId, quick, prompt) }
        } catch (stopped: Throwable) {
            endPresence(conversationId)
            throw stopped
        }
        if (routing == null) return null
        routing.failure?.let { Log.w(TAG, "room router failed; everyone may answer", it) }
        if (routing.fellBack && routing.failure == null) Log.i(TAG, "room router gave nothing readable in time; everyone may answer")
        return routing.addressing
    }

    /** The router's one call on [model], tagged with the room so its budget counts it. */
    private suspend fun askRouter(conversationId: Uuid, model: RoomQuickModel, prompt: String): String =
        engine.providerManager.getProviderByType(model.provider).generateBackgroundText(
            source = "room_route",
            conversationId = conversationId.toString(),
            providerSetting = model.provider,
            messages = listOf(UIMessage.user(prompt)),
            params = backgroundTextGenerationParams(model.model, model.reasoning).copy(maxTokens = model.maxTokens),
        ).message.toText()

    /** The last few messages before [anchor] (no whispers), oldest first: who said it and what. */
    private fun recentBefore(
        conversation: Conversation,
        anchor: UIMessage,
        host: Uuid,
        names: Map<Uuid, String>,
        owner: String,
    ): List<Pair<String, String>> =
        conversation.currentMessages.takeWhile { it.id != anchor.id }
            .filter { RoomProjection.whisperFor(it, host) == null && it.toText().isNotBlank() }
            .takeLast(ROUTE_CONTEXT_MESSAGES)
            .map { msg ->
                val who = if (msg.role == MessageRole.USER) owner else names[msg.speakerId ?: host].orEmpty()
                who to msg.toText()
            }

    /**
     * One team-task step: these members run at once, with no hand-offs, and the round's
     * aftermath (title, memory, notification) is left to the task. Null when nothing ran.
     */
    suspend fun runTeamStep(
        conversationId: Uuid,
        conversation: Conversation,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        runs: List<RoomEngineRun>,
    ): me.rerere.rikkahub.room.RoundOutcome? {
        if (runs.isEmpty()) return null
        val day = LocalDate.now().toString()
        val anchor = conversation.currentMessages.lastOrNull { RoomProjection.isOwnerTurn(it) }
        return runRound(
            conversationId, conversation, host, roster, names, settings, runs, emptyList(), anchor,
            capReached = false, day = day, team = true,
        )
    }

    /**
     * The round's presence, from scratch: who works. A member waiting on an approval keeps
     * showing it.
     */
    private fun beginPresence(
        conversationId: Uuid,
        anchorId: Uuid?,
        working: List<Uuid>,
        capReached: Boolean,
        phase: RoundPhase,
    ) {
        rooms.updateRoomPresence(conversationId) { previous ->
            val sameRound = previous.anchorId == anchorId && previous.active
            val kept = previous.members.filterValues { p -> p.state == MemberState.NEEDS_YOU }
            RoomPresence(
                anchorId = anchorId,
                members = kept - working.toSet() +
                    working.associateWith { id ->
                        val since = previous.members[id]?.takeIf { sameRound && it.state == MemberState.THINKING }?.sinceMs
                        MemberPresence(MemberState.THINKING, sinceMs = since ?: now())
                    },
                phase = phase,
                startedAtMs = if (sameRound) previous.startedAtMs else now(),
                budgetStop = capReached,
            )
        }
    }

    private suspend fun runRound(
        conversationId: Uuid,
        conversation: Conversation,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        runs: List<RoomEngineRun>,
        pendingHops: List<HopRequest>,
        anchor: UIMessage?,
        capReached: Boolean,
        day: String,
        team: Boolean,
        /** The members who answer in turn after [runs], in order ([RoomTurnQueue]). */
        waiting: List<RoomEngineRun> = emptyList(),
        /** Several members were named: their answers are compared like a wave's. */
        multiAddressed: Boolean = runs.count { it.wake.reason == WakeReason.MENTIONED } > 1,
        /** "Everyone, just this once": today's cap does not stop this round's later turns either. */
        waived: Boolean = false,
        /** When this round began (a team task's step: its own start, not the task's). */
        startedAtMs: Long = now(),
    ): me.rerere.rikkahub.room.RoundOutcome? {
        val config = conversation.roomConfig
        val owner = rooms.ownerName(settings)
        // A chat room has no standing card, split check or minutes, never folds a reply, and its
        // member-to-member turns are free (he is never asked to let them go on).
        val social = config.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
        beginPresence(
            conversationId = conversationId,
            anchorId = anchor?.id,
            working = runs.map { it.wake.member },
            capReached = capReached,
            phase = RoundPhase.WAVE,
        )

        // His cut-in: nobody else starts on the old message.
        val cutIn = CompletableDeferred<Unit>()
        rooms.roomPrepareWave(conversationId, host)
        val committed = mutableListOf<CommittedReply>()
        val committedLock = Any()
        val roundUsage = mutableListOf<UIMessage>()
        val firstVisible = ConcurrentHashMap<Uuid, Long>()
        /** Each member's current turn (what it has on screen and what it read). */
        val turns = ConcurrentHashMap<Uuid, RoomMemberTurn>()
        val queue = RoomTurnQueue(waiting)
        // A chat room: two member-to-member turns per message, free (he is never asked to let them go on).
        val guard = continueGuards.guardFor(
            conversationId,
            continuing = pendingHops.isNotEmpty(),
            budget = if (social) RoomConfig.SOCIAL_HOPS else RoomConfig.MAX_HOPS,
        )

        val providerSlots = ConcurrentHashMap<String, Semaphore>()
        // Members whose request was too long for their model, waiting for the others to finish
        // before one compaction and a retry (see retryAfterOverflow).
        val overflowWaiters: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
        val overflowLock = Mutex()
        val overflowCompacted = AtomicBoolean(false)

        /**
         * Waits until no other member is writing or queued, then compacts the room once (the
         * first overflowing member does it, later ones reuse it). False = give up and keep the
         * failure: a waiting approval (compaction must not fold it), a queued member that needs
         * this member's local-model slot (waiting would deadlock), or the turn's deadline.
         */
        suspend fun compactForOverflowRetry(member: Uuid, failed: RoomMemberTurn, deadline: Long): Boolean {
            val myKey = rooms.roomProviderKey(member, conversation, settings)
            overflowWaiters += member
            try {
                while (true) {
                    val presence = rooms.roomPresenceFlow(conversationId).value
                    if (presence.members.any { (id, p) -> id != member && p.state == MemberState.NEEDS_YOU }) return false
                    val others = presence.members.filter { (id, p) ->
                        id != member && id !in overflowWaiters && (p.live || p.state == MemberState.QUEUED)
                    }
                    if (others.isEmpty()) break
                    val blocksMySlot = myKey != null && myKey.startsWith("local:") && others.any { (id, p) ->
                        p.state == MemberState.QUEUED && rooms.roomProviderKey(id, conversation, settings) == myKey
                    }
                    if (blocksMySlot || SystemClock.elapsedRealtime() > deadline) return false
                    delay(OVERFLOW_POLL_MS)
                }
                return overflowLock.withLock {
                    // The failed attempt's empty bubble goes; the retry writes a fresh one.
                    val leftovers = failed.shownIds() + failed.ownMessages().map { it.id }
                    engine.updateConversationState(conversationId) { it.removeRoomMessages(leftovers) }
                    overflowCompacted.get() || rooms.roomCompactForOverflow(conversationId, member).also {
                        if (it) overflowCompacted.set(true)
                    }
                }
            } finally {
                overflowWaiters -= member
            }
        }

        val hooks = object : RoomRoundEngine.Hooks {
            // A team task's steps never hand off: the task decides who works next.
            // A whisper's answer stays private: no hand-offs from it.
            override val agentTalk: Boolean = config.agentTalk && !team && (runs + waiting).none { it.wake.reason == WakeReason.WHISPER }

            // Today's spend has every turn the moment it ends (runTurn records it) and every helper
            // call: past the limit (money, or the unpriced members' own tokens) nobody else starts.
            override fun budgetAllows(): Boolean =
                waived || !engine.getConversationFlow(conversationId).value.roomConfig.overBudget(day)

            override fun permitsFor(member: Uuid): Semaphore? {
                val key = rooms.roomProviderKey(member, conversation, settings) ?: return null
                return providerSlots.getOrPut(key) { Semaphore(if (key.startsWith("local:")) 1 else roster.size.coerceAtLeast(1)) }
            }

            override fun onQueued(member: Uuid) {
                rooms.updateRoomPresence(conversationId) { p ->
                    p.with(member) { old ->
                        // Shown as thinking since the message landed: it stays so.
                        if (old != null && old.state == MemberState.THINKING && old.messageIds.isEmpty()) old else MemberPresence(MemberState.QUEUED, sinceMs = now())
                    }
                }
            }

            override fun detect(result: MemberTurnResult): HopDetection {
                // "Hear X out": X's case and the others' one answer each are the whole exchange.
                if (result.wake.reason in ENDS_EXCHANGE) return HopDetection.None
                val detected = RoomHop.detect(result.text, result.member, roster, names, owner)
                // A member who answered after reading it ("Leonie, you?" in one reply, then
                // Leonie's own turn) is not asked it a second time.
                val source = result.messageId
                if (detected is HopDetection.Hop && source != null && turns[detected.target]?.read(source) == true) {
                    return HopDetection.None
                }
                return detected
            }

            // Only its thinking on screen: his correction still drops it (its thinking stays, stopped).
            override fun hasShown(member: Uuid): Boolean = turns[member]?.wordsShown() == true

            override suspend fun nextPhase(results: List<MemberTurnResult>): List<RoomEngineRun> {
                // His cut-in: the members still waiting would answer the old message.
                if (cutIn.isCompleted) {
                    queue.clear()
                    return emptyList()
                }
                // The newest reply asked one of the members still waiting by name: it answers next.
                val asked = results.lastOrNull()
                    ?.takeIf { agentTalk && it.outcome == TurnOutcome.Spoke }
                    ?.let { detect(it) as? HopDetection.Hop }
                val next = queue.next(results, asked, hopsLeft = (guard.budget - guard.hopsUsed).coerceAtLeast(0))
                return listOfNotNull(next)
            }

            override suspend fun runMember(request: RoomEngineRun): MemberTurnResult {
                val first = runTurn(request)
                // A host answering alone that stayed quiet would leave him with no answer at all:
                // once more, told nobody else will answer (not once he has written again).
                val again = RoomPass.answerAlone(request.wake)?.takeIf { first.outcome == TurnOutcome.Passed && !cutIn.isCompleted }
                val result = if (again == null) {
                    first
                } else {
                    Log.i(TAG, "room host passed with nobody else to answer; it answers again")
                    runTurn(request.copy(wake = again))
                }
                // A pass leaves no message here, so it is kept on his message for the others' history.
                if (!team && result.outcome == TurnOutcome.Passed) markPassed(conversationId, result.member, anchor)
                return result
            }

            suspend fun runTurn(request: RoomEngineRun): MemberTurnResult {
                val member = request.wake.member
                // Each turn has its own time budget: the members answer one after another, so one
                // deadline for the round ran out on the later ones (they "passed" without running).
                val deadline = turnDeadlineFrom(SystemClock.elapsedRealtime())
                // His cut-in dropped this turn before it showed a word: its thinking-only bubble goes
                // (a plain Stop keeps its stopped card).
                var stoppedByCut = false
                var current: RoomMemberTurn? = null
                try {
                    fun newTurn() = RoomMemberTurn(
                        member = member,
                        wake = request.wake,
                        kind = request.kind,
                        anchorId = anchor?.id,
                        excludedNow = { rooms.roomPresenceFlow(conversationId).value.inFlightExcept(member) },
                        write = { transform -> engine.updateConversationState(conversationId, transform) },
                        onPhase = { state, tool, ids ->
                            if (ids.isNotEmpty()) firstVisible.putIfAbsent(member, now())
                            rooms.updateRoomPresence(conversationId) { p ->
                                p.with(member) { old -> MemberPresence(state, tool, ids, old?.sinceMs ?: now()) }
                            }
                        },
                        cue = RoomCueExtras(
                            voice = config.voiceOf(member),
                            request = request.request,
                            hopsLeft = request.hopsLeft,
                            noHandBack = request.noHandBack,
                            note = request.note,
                            task = request.task,
                        ),
                        // One answering him shows its thinking as it streams; a team step posts as it is.
                        showsThinking = !team && RoomVisibility.showsThinking(request.wake.reason),
                        // A crew task in a one-to-one chat: no room context carries the cue there.
                        inlineCue = request.task.takeIf { !conversation.roomMode.isRoom },
                    )
                    var turn = newTurn().apply { overflowRetryPending = true }
                    current = turn
                    turns[member] = turn
                    rooms.updateRoomPresence(conversationId) { p ->
                        p.with(member) { old ->
                            val since = old?.takeIf { it.state == MemberState.THINKING || it.state == MemberState.QUEUED }?.sinceMs
                            MemberPresence(MemberState.THINKING, sinceMs = since ?: now())
                        }
                    }
                    var retried = false
                    while (true) {
                        try {
                            engine.handleMessageComplete(
                                conversationId = conversationId,
                                speakerAssistantId = member,
                                roomWake = request.wake,
                                roomTurn = turn,
                                turnDeadlineMs = deadline,
                            )
                        } catch (cancelled: CancellationException) {
                            stoppedByCut = cutIn.isCompleted
                            throw cancelled
                        } catch (failure: Exception) {
                            // No usable model, provider off: say so.
                            val who = names[member]?.ifBlank { null } ?: "A member"
                            engine.addError(IllegalStateException("$who: ${failure.message ?: failure.javaClass.simpleName}", failure), conversationId)
                            return MemberTurnResult(member, request.wake, TurnOutcome.Failed(failure))
                        } finally {
                            // Paid for even when stopped: today's spend counts it the moment the
                            // turn ends, not when the whole round does (a process death mid-round
                            // lost it). The round keeps its own list for the record and the receipt.
                            synchronized(roundUsage) { roundUsage += turn.ownMessages() }
                            recordSpend(conversationId, turn.ownMessages(), settings)
                            rooms.clearRoomNudges(conversationId, member)
                        }
                        // A request too long for this member's model, before it wrote or ran anything:
                        // once the others are done, compact once and run the member again, as a 1:1
                        // chat does. Compacting while others were still writing could fold their
                        // half-written replies into the summary.
                        if (retried || !overflowRetryable(turn.failure, turn.ownMessages())) break
                        retried = true
                        if (!compactForOverflowRetry(member, turn, deadline)) {
                            // The retry can't run: show the error the engine held back.
                            turn.failure?.let { engine.addError(it, conversationId) }
                            break
                        }
                        turn = newTurn()
                        current = turn
                        turns[member] = turn
                        rooms.updateRoomPresence(conversationId) { p ->
                            p.with(member) { MemberPresence(MemberState.THINKING, sinceMs = now()) }
                        }
                    }
                    val (result, shown) = settle(conversationId, turn, request, names, owner, committed, committedLock, multiAddressed, anchor?.id, social)
                    if (shown) firstVisible.putIfAbsent(member, now())
                    return result.copy(firstVisibleAtMs = firstVisible[member])
                } finally {
                    val stopped = current
                    if (stoppedByCut && stopped != null && !stopped.wordsShown()) {
                        val ids = stopped.shownIds()
                        if (ids.isNotEmpty()) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                engine.updateConversationState(conversationId) { it.removeRoomMessages(ids) }
                            }
                        }
                    }
                }
            }

            override fun onFinished(result: MemberTurnResult) {
                val state = when (val outcome = result.outcome) {
                    TurnOutcome.Spoke, TurnOutcome.Duplicate -> MemberState.DONE
                    TurnOutcome.Passed -> MemberState.PASSED
                    TurnOutcome.Reacted -> MemberState.REACTED
                    TurnOutcome.Parked -> MemberState.NEEDS_YOU
                    is TurnOutcome.Failed -> MemberState.FAILED.also { Log.w(TAG, "room member failed", outcome.error) }
                    TurnOutcome.Stopped -> MemberState.STOPPED
                }
                val mine = turns[result.member]?.ownIds().orEmpty()
                rooms.updateRoomPresence(conversationId) { p ->
                    p.with(result.member) { old ->
                        MemberPresence(
                            state = state,
                            // A reply shown whole at the end of its turn: its ids come from the turn.
                            messageIds = old?.messageIds.orEmpty().ifEmpty { turns[result.member]?.shownIds()?.toList().orEmpty() },
                            sinceMs = now(),
                        )
                    }.copy(phase = RoundPhase.HOPS, typingIn = p.typingIn - mine)
                }
            }
        }

        val engine = RoomRoundEngine(hooks)
        cutIns[conversationId] = cutIn
        settling.remove(conversationId)
        engines[conversationId] = engine
        if (pendingInterrupt.remove(conversationId)) {
            engine.interrupt()
            cutIn.complete(Unit)
        }
        var outcome: me.rerere.rikkahub.room.RoundOutcome? = null
        try {
            // One phase per member answering in turn.
            outcome = engine.run(
                wave = runs,
                guard = guard,
                pendingHops = pendingHops,
                maxPhases = maxOf(roster.size, runs.size + waiting.size),
            )
        } finally {
            // Marked before the engine is gone: no gap where his message would be kept as a
            // cut-in for the next round.
            settling += conversationId
            engines.remove(conversationId)
            cutIns.remove(conversationId, cutIn)
            pendingInterrupt.remove(conversationId)
            // Stopped or not: what was spent is counted, and nobody is left looking busy.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                finishRound(conversationId, anchor?.id, outcome, guard, roundUsage, settings, host, names, startedAtMs, quiet = team, social = social)
            }
        }
        return outcome
    }

    private suspend fun finishRound(
        conversationId: Uuid,
        anchorId: Uuid?,
        outcome: me.rerere.rikkahub.room.RoundOutcome?,
        guard: RoomHopGuard,
        roundUsage: List<UIMessage>,
        settings: Settings,
        host: Uuid,
        names: Map<Uuid, String>,
        startedAtMs: Long,
        /** A team-task step: the task finishes the round itself (one title, memory pass, notice). */
        quiet: Boolean = false,
        /** A chat room: no split check and no standing card after it. */
        social: Boolean = false,
    ) {
        // A chat room never asks him to let them go on: its two free member-to-member turns are all.
        val offersMore = !quiet && !social && outcome != null && outcome.leftOver.isNotEmpty() && !outcome.interrupted
        if (offersMore) {
            leftOver[conversationId] = outcome!!.leftOver
            continueGuards.keep(conversationId, guard)
        }
        // Today's spend already has every turn (runTurn records each as it ends); the round's
        // cost goes on its record only.
        val cost = roundCost(roundUsage, settings)
        // The closing line's receipt: each member's time and cost, passes included.
        val receipts = roomReceipts(synchronized(roundUsage) { roundUsage.toList() }, host) { turns ->
            me.rerere.rikkahub.data.ai.cost.conversationCost(turns) { id -> id?.let { settings.findModelById(it) } }?.usd
        }
        val endedAt = now()
        engine.updateConversationState(conversationId) { current ->
            current.copy(
                roomConfig = current.roomConfig.copy(
                    lastRound = RoomRoundRecord(
                        anchorId = anchorId?.toString(),
                        outcomes = outcome?.results.orEmpty().map { result ->
                            RoomMemberOutcome(member = result.member.toString(), outcome = outcomeWire(result.outcome))
                        },
                        hops = guard.hopsUsed,
                        costUsd = cost,
                        endedAtMs = endedAt,
                        workedMs = RoomRoundRecord.workedMs(startedAtMs, endedAt),
                        receipts = receipts,
                        stopped = outcome == null,
                    ).after(current.roomConfig.lastRound),
                )
            )
        }
        rooms.updateRoomPresence(conversationId) { presence ->
            presence.copy(
                // Anyone still shown as working was stopped.
                members = presence.members.mapValues { (_, p) ->
                    if (p.live || p.state == MemberState.QUEUED) p.copy(state = MemberState.STOPPED, toolName = null) else p
                },
                phase = if (quiet) RoundPhase.HOPS else RoundPhase.ENDED,
                hopsUsed = guard.hopsUsed,
                continueOffer = offersMore,
                budgetStop = presence.budgetStop || outcome?.budgetStopped == true,
                typingIn = emptySet(),
            )
        }
        val results = outcome?.results.orEmpty()
        val spoke = results.filter { it.outcome == TurnOutcome.Spoke || it.outcome == TurnOutcome.Duplicate }
        if (!quiet && !social) {
            val question = anchorId?.let { id -> engine.getConversationFlow(conversationId).value.currentMessages.firstOrNull { it.id == id } }?.toText()
            if (rooms.roomSplit.worthChecking(question, results)) {
                rooms.launchRoomSplitCheck(conversationId) { rooms.roomSplit.check(conversationId, question!!, results, names) }
            }
            // Where the room stands, for every member's next turn (never from a whisper).
            if (results.none { it.wake.reason == WakeReason.WHISPER } && rooms.roomStanding.worthWriting(results)) {
                rooms.launchRoomStanding(conversationId) {
                    rooms.roomStanding.write(conversationId, question.orEmpty(), anchorId, results, names)
                }
            }
        }
        rooms.clearAllRoomNudges(conversationId)
        if (!quiet) rooms.roomRoundFinished(
            conversationId = conversationId,
            hostId = host,
            speakers = spoke.map { it.member }.distinct(),
            names = names,
            private = results.any { it.wake.reason == WakeReason.WHISPER },
        )
        // Today's minutes, a little after the room goes quiet (never from a whisper).
        if (!quiet && results.none { it.wake.reason == WakeReason.WHISPER }) rooms.launchRoomMinutes(conversationId)
        Log.i(
            TAG,
            "room round: ${results.size} turn(s), spoke=${spoke.size}, hops=${guard.hopsUsed}, " +
                "leftOver=${outcome?.leftOver?.size ?: 0}, interrupted=${outcome?.interrupted}, cost=$cost",
        )
    }

    /**
     * The owner approved a tool a member parked. The member carries on in its own message, which
     * goes last in its request even when colleagues wrote after it (the loop resumes the last
     * message), and it writes only into that message.
     */
    suspend fun resume(conversationId: Uuid, member: Uuid, messageId: Uuid) {
        val turn = RoomMemberTurn(
            member = member,
            wake = RoomWake(member, isLast = false, reason = WakeReason.CONTINUED),
            kind = RoomMemberTurn.Kind.RESUME,
            anchorId = null,
            ownOpen = setOf(messageId),
            excludedNow = { rooms.roomPresenceFlow(conversationId).value.inFlightExcept(member) },
            write = { transform -> engine.updateConversationState(conversationId, transform) },
            onPhase = { state, tool, ids ->
                rooms.updateRoomPresence(conversationId) { p ->
                    p.with(member) { old -> MemberPresence(state, tool, ids, old?.sinceMs ?: now()) }
                }
            },
        )
        rooms.updateRoomPresence(conversationId) { p -> p.with(member) { MemberPresence(MemberState.THINKING, sinceMs = now()) } }
        try {
            engine.handleMessageComplete(
                conversationId = conversationId,
                speakerAssistantId = member,
                roomTurn = turn,
                turnDeadlineMs = turnDeadlineFrom(SystemClock.elapsedRealtime()),
            )
        } finally {
            rooms.clearRoomNudges(conversationId, member)
            val state = when {
                turn.failure != null -> MemberState.FAILED
                turn.parkedToolIds().isNotEmpty() -> MemberState.NEEDS_YOU
                else -> MemberState.DONE
            }
            rooms.updateRoomPresence(conversationId) { p ->
                p.with(member) { old -> MemberPresence(state, messageIds = old?.messageIds.orEmpty(), sinceMs = now()) }
            }
        }
        turn.reveal()
        // The round it was holding open can settle now (its closing line shows).
        val outcome = when {
            turn.failure != null -> "failed"
            turn.parkedToolIds().isNotEmpty() -> "parked"
            turn.finalText().isNotBlank() -> "spoke"
            else -> "passed"
        }
        engine.updateConversationState(conversationId) { current ->
            val record = current.roomConfig.lastRound ?: return@updateConversationState current
            val next = record.resumed(member, messageId, outcome, current.currentMessages)
            if (next == record) current else current.copy(roomConfig = current.roomConfig.copy(lastRound = next))
        }
        engine.getConversationFlow(conversationId).value.currentMessages.firstOrNull { it.id == messageId }?.let { resumed ->
            recordSpend(conversationId, listOf(resumed), me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow))
        }
        engine.persistLiveState(conversationId)
        // "Allow for this task" ends with the task, as after any turn.
        val waits = engine.getConversationFlow(conversationId).value.currentMessages
            .any { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }
        if (!waits) me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
    }

    /**
     * A regenerated or "ask as" member reply ([fresh], the new version in its place) that called
     * room_pass instead of answering, read through [RoomCommit] as a round's turn is: it shows as
     * the member passing (its cost kept), and an emoji it gave lands as its reaction on the owner
     * message it answered. Nothing changes when it made no such call, or ran another tool too.
     */
    suspend fun settleRegenerated(conversationId: Uuid, fresh: UIMessage, wake: RoomWake?) {
        val call = RoomPass.call(listOf(fresh)) ?: return
        if (fresh.parts.any { it is UIMessagePart.Tool && !RoomPass.isPassTool(it) }) return
        val member = fresh.speakerId ?: return
        val decision = RoomCommit.decide(
            text = fresh.toText(),
            usedTools = false,
            wake = RoomCommit.judged(wake ?: RoomWake(member, isLast = false, reason = WakeReason.MENTIONED)),
            selfName = "",
            names = emptyMap(),
            committed = emptyList(),
            passCall = call,
        )
        engine.updateConversationState(conversationId) { current ->
            val passed = current.updateRoomMessage(fresh.id) { it.copy(parts = emptyList(), stopReason = RoomPass.STOP_REASON) }
            val react = decision as? CommitDecision.React ?: return@updateConversationState passed
            val target = react.targetId
                ?: current.currentMessages.takeWhile { it.id != fresh.id }.lastOrNull { RoomProjection.isOwnerTurn(it) }?.id
                ?: return@updateConversationState passed
            passed.updateRoomMessage(target) { message ->
                message.copy(annotations = message.annotations.withReaction(Reaction(react.emoji, member.toString(), kind = react.kind)))
            }
        }
        engine.persistLiveState(conversationId)
    }

    /**
     * Settles a finished member turn: what goes on screen, what folds, what becomes an emoji.
     * Second: whether the reply is now on screen.
     */
    private suspend fun settle(
        conversationId: Uuid,
        turn: RoomMemberTurn,
        request: RoomEngineRun,
        names: Map<Uuid, String>,
        owner: String,
        committed: MutableList<CommittedReply>,
        lock: Any,
        multiAddressed: Boolean,
        anchorId: Uuid?,
        /** A chat room: never folded, and "yes!" or "same" is a message. */
        social: Boolean = false,
    ): Pair<MemberTurnResult, Boolean> {
        val member = turn.member
        val wake = request.wake
        val selfName = names[member].orEmpty()
        // An answer to a dissenter's case may open with "CHANGED: <earlier view>": nobody sees or
        // reads that opening; the reply keeps the view instead (the mind-change trail), and is
        // judged by what follows it. One that is only its marker concedes with a 👍.
        val read = RoomMindChange.read(wake.reason, turn.finalText(), selfName)
        val marker = read.marker
        val unmark: (UIMessage) -> UIMessage = { RoomMindChange.stamped(it, marker, selfName, read.viewOnly) }
        val text = read.text.trim()
        turn.failure?.let { failure ->
            // As in a 1:1 chat, the words it wrote before it failed show, marked failed.
            val revealed = !turn.wordsShown() && turn.revealFailed(unmark)
            if (marker != null) {
                engine.updateConversationState(conversationId) { current ->
                    turn.ownIds().fold(current) { next, id -> next.updateRoomMessage(id, unmark) }
                }
            }
            return MemberTurnResult(member, wake, TurnOutcome.Failed(failure)) to revealed
        }
        val own = turn.ownMessages()
        val lastId = own.lastOrNull()?.id
        if (turn.parkedToolIds().isNotEmpty()) {
            turn.reveal(edit = unmark)
            return MemberTurnResult(member, wake, TurnOutcome.Parked, lastId, text) to true
        }
        val snapshot = synchronized(lock) { committed.toList() }
        // A member answering in turn is judged like a hand-off from the first answer it read:
        // staying quiet is fine, "agreed" or an emoji becomes a reaction on that answer, and a
        // repeat folds under the reply it repeats.
        val judged = RoomCommit.judged(wake)
        // A chat room never folds: two friends saying the same warm thing is chat, not a repeat.
        val mayFold = !social
        val lexical = RoomCommit.decide(
            text = text,
            usedTools = turn.usedTools(),
            wake = judged,
            selfName = selfName,
            names = names,
            committed = snapshot,
            hopSource = request.hopSource,
            multiAddressed = multiAddressed,
            mayFold = mayFold,
            // A chat room: "haha same" or "yes!" is a message ("Agreeing can be a message too").
            keepsAgreement = social,
            // It called room_pass: it stays quiet, or its emoji is the reaction.
            passCall = turn.passCall(),
        )
        // Said again in other words: the meaning-level check, before anyone sees it. Not for a
        // member who read the answer before its turn: a push back worded like it would fold as
        // "agrees" (the near-copy check above still folds a plain repeat).
        val decision = if (lexical == CommitDecision.Post && mayFold && own.isNotEmpty() && !turn.usedTools() &&
            comparable(judged, multiAddressed) && wake.reason != WakeReason.CHIME
        ) {
            semanticRepeat(text, member, snapshot, names.values + owner)?.let { CommitDecision.Duplicate(it) } ?: lexical
        } else {
            lexical
        }
        return when (decision) {
            CommitDecision.Post -> {
                if (own.isEmpty()) return MemberTurnResult(member, wake, TurnOutcome.Passed) to false
                // Words held back while it might still pass arrive now: they type in at reading
                // pace, the member's face at work.
                val typing = turn.heldIds()
                val typeInMs = if (typing.isEmpty()) 0L else RoomVisibility.typeInMs(text.length, rooms.reducedMotion())
                if (typeInMs > 0) {
                    rooms.updateRoomPresence(conversationId) { p ->
                        p.with(member) { old ->
                            (old ?: MemberPresence(MemberState.WRITING, sinceMs = now())).copy(
                                state = MemberState.WRITING,
                                toolName = null,
                                messageIds = (old?.messageIds.orEmpty() + typing).distinct(),
                            )
                        }.copy(typingIn = p.typingIn + typing)
                    }
                }
                turn.reveal(edit = unmark)
                synchronized(lock) { committed += CommittedReply(member, lastId!!, text) }
                if (typeInMs > 0) delay(typeInMs)
                MemberTurnResult(member, wake, TurnOutcome.Spoke, lastId, text) to true
            }
            is CommitDecision.Duplicate -> {
                // Folded on its way in, in the same write as the "agrees" reaction: it never
                // shows as a bubble that then vanishes. It keeps whether its request carried the
                // reply it repeats, so its "agrees" can say "after reading" or "independently".
                val target = decision.targetId
                val mark = UIMessageAnnotation.RoomTurn(
                    reason = me.rerere.rikkahub.room.ROOM_FOLDED_REASON,
                    target = target.toString(),
                    blind = !turn.read(target),
                )
                turn.reveal(
                    edit = { message ->
                        val clean = unmark(message)
                        clean.copy(annotations = clean.annotations.filterNot { it is UIMessageAnnotation.RoomTurn } + mark)
                    },
                    then = { current ->
                        current.updateRoomMessage(target) { message ->
                            message.copy(
                                annotations = message.annotations.withReaction(
                                    Reaction(RoomCommit.AGREE_EMOJI, member.toString(), kind = "dup", messageId = lastId?.toString())
                                )
                            )
                        }
                    },
                )
                MemberTurnResult(member, wake, TurnOutcome.Duplicate, lastId, text) to true
            }
            CommitDecision.Silent -> {
                hide(conversationId, turn)
                MemberTurnResult(member, wake, TurnOutcome.Passed) to false
            }
            is CommitDecision.React -> {
                hide(conversationId, turn)
                val target = decision.targetId ?: anchorId
                if (target != null) {
                    engine.updateConversationState(conversationId) { current ->
                        current.updateRoomMessage(target) { message ->
                            message.copy(
                                annotations = message.annotations.withReaction(
                                    Reaction(decision.emoji, member.toString(), kind = decision.kind)
                                )
                            )
                        }
                    }
                }
                MemberTurnResult(member, wake, TurnOutcome.Reacted) to false
            }
        }
    }

    /** Replies compared with the round's earlier ones (as [RoomCommit] compares near-copies). */
    private fun comparable(wake: RoomWake, multiAddressed: Boolean): Boolean =
        wake.reason in COMPARED_WAKES || (wake.reason == WakeReason.MENTIONED && multiAddressed)

    /**
     * The earlier reply of this round that [text] says again in other words (embedding cosine
     * plus [RoomSimilarity.isSemanticRepeat]'s guards), or null: none, no embedding model, or the
     * check took too long (then the reply simply shows).
     */
    private suspend fun semanticRepeat(text: String, member: Uuid, shown: List<CommittedReply>, strip: Collection<String>): Uuid? {
        // Chat-sized replies only: a long answer is not "the same point" as a short one anyway.
        val earlier = shown.filter { it.member != member && it.text.isNotBlank() && it.text.length <= SEMANTIC_MAX_CHARS * 2 }
        if (earlier.isEmpty() || text.isBlank() || text.length > SEMANTIC_MAX_CHARS) return null
        val gateway = embeddings ?: return null
        return try {
            withTimeoutOrNull(SEMANTIC_TIMEOUT_MS) {
                val mine = gateway.embedText(text) ?: return@withTimeoutOrNull null
                earlier.firstOrNull { reply ->
                    val theirs = gateway.embedText(reply.text) ?: return@firstOrNull false
                    RoomSimilarity.isSemanticRepeat(text, reply.text, RoomSimilarity.cosine(mine, theirs), strip)
                }?.messageId
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room repeat check failed; the reply shows", failure)
            null
        }
    }

    /** A pass or a reaction: what it showed goes; a host's thinking stays as a finished card. */
    private fun hide(conversationId: Uuid, turn: RoomMemberTurn) {
        if (turn.shownIds().isNotEmpty()) engine.updateConversationState(conversationId) { turn.withdraw(it) }
    }

    /**
     * [member] passed on his [anchor]. Nothing of the turn stays on screen, so the pass is kept on
     * his message (a "pass" reaction the chat does not draw) for every member's history.
     */
    private fun markPassed(conversationId: Uuid, member: Uuid, anchor: UIMessage?) {
        val target = anchor?.takeIf { message ->
            RoomProjection.isOwnerTurn(message) &&
                message.annotations.none { it is UIMessageAnnotation.RoomTurn && it.reason == RoomProjection.WHISPER_REASON }
        }?.id ?: return
        engine.updateConversationState(conversationId) { current ->
            current.updateRoomMessage(target) { message ->
                message.copy(annotations = message.annotations.withReaction(Reaction("", member.toString(), kind = RoomPass.REACTION_KIND)))
            }
        }
    }

    /** "thanks!": a heart from the owner on each target member's last message; nobody is woken. */
    private suspend fun addHearts(conversationId: Uuid, members: List<Uuid>, anchorId: Uuid?) {
        if (members.isEmpty()) return
        engine.updateConversationState(conversationId) { current ->
            var next = current
            members.forEach { member ->
                val target = current.currentMessages.lastOrNull {
                    it.role == MessageRole.ASSISTANT && it.speakerId == member && it.id != anchorId
                } ?: current.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT && member == (it.speakerId ?: current.roomHostId ?: current.assistantId) }
                if (target != null) {
                    next = next.updateRoomMessage(target.id) { message ->
                        message.copy(annotations = message.annotations.withReaction(Reaction("❤️", "owner", kind = "ack")))
                    }
                }
            }
            next
        }
        engine.persistLiveState(conversationId)
    }

    /** What a reply quotes: the message he swiped, else the member's latest; "Hear X out", X's latest. */
    private fun replyNote(conversation: Conversation, anchor: UIMessage?, member: Uuid): String? =
        RoomProjection.repliedText(anchor, conversation.currentMessages, member)?.take(REPLY_NOTE)

    /**
     * Adds [messages]' usage to today's room spend. A round's turns come through here one by one,
     * each as it ends (runTurn's finally), and the round itself adds nothing. A resumed member
     * turn, a regenerate and an "ask as" go through this too: they used to add nothing, so a room
     * past its daily cap kept spending. Only the tokens of a message whose model has no price
     * count toward the unpriced allowance.
     */
    fun recordSpend(conversationId: Uuid, messages: List<UIMessage>, settings: Settings) {
        val priced = messages.filter { it.usage != null }
        if (priced.isEmpty()) return
        // A sign-in (Codex, Grok, Gemini) or an on-phone model has a list price but costs him
        // nothing per token: it counts toward the unpriced allowance, never the dollar limit.
        val (paid, free) = priced.partition { message ->
            me.rerere.rikkahub.subagent.SubAgentBudget.paysPerToken(
                settings.findModelById(message.modelId)?.findProvider(settings.providers),
            ) && rooms.roomPriceOf(message, settings) != null
        }
        val cost = roundCost(paid, settings)
        val tokens = priced.sumOf { uncachedTokens(it) }
        val unpriced = free.sumOf { uncachedTokens(it) }
        val day = LocalDate.now().toString()
        engine.updateConversationState(conversationId) { current ->
            val today = current.roomConfig.spentToday(day)
            current.copy(
                roomConfig = current.roomConfig.copy(
                    spend = RoomSpend(
                        day = day,
                        usd = today.usd + cost,
                        tokens = today.tokens + tokens,
                        unpricedTokens = today.unpricedTokens + unpriced,
                    ),
                ),
            )
        }
    }

    private fun uncachedTokens(message: UIMessage): Long {
        val usage = message.usage ?: return 0
        return (usage.promptTokens - usage.cachedTokens + usage.completionTokens).toLong().coerceAtLeast(0)
    }

    private fun roundCost(messages: List<UIMessage>, settings: Settings): Double {
        val snapshot = synchronized(messages) { messages.toList() }
        return me.rerere.rikkahub.data.ai.cost.conversationCost(snapshot) { id -> id?.let { settings.findModelById(it) } }?.usd ?: 0.0
    }

    private fun outcomeWire(outcome: TurnOutcome): String = when (outcome) {
        TurnOutcome.Spoke -> "spoke"
        TurnOutcome.Passed -> "passed"
        TurnOutcome.Reacted -> "reacted"
        TurnOutcome.Duplicate -> "agreed"
        TurnOutcome.Parked -> "parked"
        is TurnOutcome.Failed -> "failed"
        TurnOutcome.Stopped -> "stopped"
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val REPLY_NOTE = 80

        /** Wakes whose replies are compared with the round's earlier ones ([RoomCommit]'s set). */
        val COMPARED_WAKES = setOf(WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.ADDRESSED, WakeReason.INVITED)

        /** "Hear X out": X's case and the others' one answer each hand nothing on. */
        val ENDS_EXCHANGE = setOf(WakeReason.HEAR_OUT, WakeReason.HEAR_OUT_REPLY)
    }
}

/**
 * A room member's turn failed only because its request was too long for its model, before it
 * wrote anything or ran a tool: a compaction and one retry cannot repeat work or a side effect.
 */
internal fun overflowRetryable(failure: Throwable?, own: List<UIMessage>): Boolean =
    failure != null && failure.isContextLimitError() &&
        own.none { message -> message.toText().isNotBlank() || message.getTools().any { it.isExecuted } }

private const val OVERFLOW_POLL_MS = 500L

/** Members still writing (or parked) other than [self]: a member's input never includes them. */
internal fun RoomPresence.inFlightExcept(self: Uuid): Set<Uuid> =
    members.filter { (id, p) -> id != self && (p.live || p.state == MemberState.NEEDS_YOU) }
        .values.flatMap { it.messageIds }.toSet()

/** The engine's run request, under a shorter name for this file. */
internal typealias RoomEngineRun = RoomRoundEngine.MemberRun

/** His quick burst that ends at [anchor] ([RoomBurst.of]), oldest first; [anchor] alone when it is not in [messages]. */
internal fun roomBurst(messages: List<UIMessage>, anchor: UIMessage?): List<UIMessage> {
    val at = anchor?.let { mine -> messages.indexOfFirst { it.id == mine.id } } ?: -1
    return if (at >= 0) RoomBurst.of(messages, at) else listOfNotNull(anchor)
}

/**
 * His newest message in the room ([anchor]) as the in-turn plan reads it: his [burst] as one
 * message, the member he replied or whispered to, the one he asked to hear out, the last member
 * who spoke and who spoke most recently. Who answers is `RoomInTurn.plan(...)` on it, with the
 * router's reading as its addressing when no hard rule decides; nothing here calls a model or
 * changes the room.
 */
internal fun roomWaveInput(
    conversation: Conversation,
    anchor: UIMessage?,
    roster: List<Uuid>,
    host: Uuid,
    names: Map<Uuid, String>,
    owner: String,
    capReached: Boolean,
    burst: List<UIMessage> = roomBurst(conversation.currentMessages, anchor),
): WaveInput {
    val messages = conversation.currentMessages
    val config = conversation.roomConfig
    return WaveInput(
        text = RoomBurst.text(burst),
        hasAttachments = burst.any { message -> message.parts.any { it !is UIMessagePart.Text } },
        members = roster,
        hostId = host,
        names = names,
        ownerName = owner,
        voiceOf = config::voiceOf,
        replyTo = anchor?.annotations?.filterIsInstance<UIMessageAnnotation.RoomTurn>()
            ?.firstOrNull { it.reason == RoomProjection.REPLY_REASON }
            ?.addressedBy?.let(::roomMemberId),
        whisperTo = anchor?.let { RoomProjection.whisperFor(it, host) },
        hearOut = anchor?.let(RoomProjection::hearOutFor),
        capReached = capReached,
        lastAgent = RoomInTurn.lastAgent(messages, host),
        recentSpeakers = RoomInTurn.recentSpeakers(messages, host),
    )
}

/** The roster member a worker's result belongs to, when the message is one and names it. */
internal fun roomResultRequester(message: UIMessage, roster: List<Uuid>): Uuid? =
    message.parts.filterIsInstance<UIMessagePart.SubAgentResult>().firstNotNullOfOrNull { part ->
        part.requester?.let { raw ->
            try {
                Uuid.parse(raw)
            } catch (notAnId: IllegalArgumentException) {
                null
            }
        }
    }?.takeIf { it in roster }

package me.rerere.rikkahub.service.chat

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.ai.isContextLimitError
import java.util.concurrent.atomic.AtomicBoolean
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.data.ai.turnDeadlineFrom
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.removeRoomMessages
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.room.AfterLead
import me.rerere.rikkahub.room.CommitDecision
import me.rerere.rikkahub.room.CommittedReply
import me.rerere.rikkahub.room.HopDetection
import me.rerere.rikkahub.room.HopRequest
import me.rerere.rikkahub.room.MemberPresence
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.MemberTurnResult
import me.rerere.rikkahub.room.RoomCommit
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomCueExtras
import me.rerere.rikkahub.room.RoomDissent
import me.rerere.rikkahub.room.RoomFollowUp
import me.rerere.rikkahub.room.RoomHop
import me.rerere.rikkahub.room.RoomHopGuard
import me.rerere.rikkahub.room.RoomLeadFirst
import me.rerere.rikkahub.room.RoomMemberOutcome
import me.rerere.rikkahub.room.RoomMemberTurn
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomRevealQueue
import me.rerere.rikkahub.room.RoomVisibility
import me.rerere.rikkahub.room.RoomRoundEngine
import me.rerere.rikkahub.room.RoomRoundRecord
import me.rerere.rikkahub.room.RoomSimilarity
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.RoomWavePlanner
import me.rerere.rikkahub.room.RoundPhase
import me.rerere.rikkahub.room.TurnOutcome
import me.rerere.rikkahub.room.WakeReason
import me.rerere.rikkahub.room.WaveInput
import me.rerere.rikkahub.room.WavePlan
import me.rerere.rikkahub.room.roomReceipts
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.room.RoomSelector
import me.rerere.rikkahub.room.RoomQuickLimits
import me.rerere.rikkahub.room.RoomQuickModel
import me.rerere.rikkahub.room.roomQuickModel

private const val TAG = "ChatService"

/** The room pick: context it reads, its time limit and its answer size. */
private const val PICK_CONTEXT_MESSAGES = 6
private const val PICK_TIMEOUT_MS = 6_000L
private const val PICK_TOKENS = 120

/**
 * The call after the lead's answer: its time limit (longer on the lead's own model, which may be a
 * slower one) and its answer size (an entry per member, a line each at most). A lead model that
 * always thinks gets room for its thinking: its thinking counts against the same output limit, and
 * at 320 tokens the answer would come back empty every round.
 */
private val READ_LIMITS = RoomQuickLimits(
    fastTimeoutMs = 8_000L,
    ownTimeoutMs = 15_000L,
    tokens = 320,
    thinkingTimeoutMs = 25_000L,
    thinkingTokens = 3_000,
)

/**
 * The model the call after the lead's answer runs on ([roomQuickModel]): the fast model, else the
 * lead's own ([leadModelId]) with no reasoning, so a room without a fast model still reacts instead
 * of every member answering in full. Null when neither can run.
 */
internal fun roomReadModel(settings: Settings, leadModelId: Uuid?): RoomQuickModel? =
    roomQuickModel(settings, leadModelId, READ_LIMITS)

/** The meaning-level repeat check: replies it reads at most, and how long a reveal may wait for it. */
private const val SEMANTIC_MAX_CHARS = 1_200
private const val SEMANTIC_TIMEOUT_MS = 2_500L

/**
 * Lead first, while a round runs: who reads the lead's answer next. With [reads], one fast call
 * reads the answer first and decides the chime-ins ([RoomSelector.afterLead]): until then none of
 * them is "up next", so nobody looks busy for nothing.
 */
internal class LeadFirstPlan(
    @Volatile var lead: Uuid,
    /** Planned after the lead and not started yet ([WavePlan.Wake.chimes]). */
    @Volatile var waiting: List<RoomWake>,
    /** The call after the lead decides the chime-ins (else each of them reads the answer and answers). */
    val reads: Boolean = false,
) {
    /** How many of their own memories fit his message, per chime-in: looked up while the lead writes. */
    @Volatile var privateHits: Deferred<Map<Uuid, Int>>? = null

    /** The chime-ins whose line pushed back on the lead (from the call after the lead). */
    @Volatile var pushBacks: Set<Uuid> = emptySet()

    /** The lead's one comeback for this message has run (or been set off). */
    @Volatile var comebackUsed: Boolean = false

    /** Planned to speak after the lead and not started yet; with [reads], chime-ins only once they have a line. */
    fun upcoming(): List<Uuid> =
        waiting.filter { !reads || it.reason != WakeReason.CHIME }.map { it.member }.filter { it != lead }
}

/**
 * Rooms where everyone answers at once: plans the wave, runs it through [RoomRoundEngine] against
 * the real member turns, then settles each finished turn (post it, fold a near-copy under the
 * reply it repeats, turn a PASS into a raised hand or nothing, turn REACT into an emoji) and
 * does the once-per-round work (title, memory, today's spend, the notification).
 *
 * Lead first (the default), the wave is one lead; one fast call then reads its answer and gives
 * each other member an emoji, a line to add or to push back with, or nothing, and only a line
 * costs a model call. A push back that shows gets the lead's one comeback, by name.
 * Either way the members work at once but appear one at a time ([RoomRevealQueue]).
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

    /**
     * Completed when the owner cuts in on the running round: the call after the lead stops waiting
     * on its answer at once (the engine only sees the cut-in once that call is over).
     */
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
     * The owner sent a new message while a round runs: hand-offs, waiting members and members
     * with nothing on screen yet are dropped.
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
     * over from the last round; [forced] runs one member alone (a raised hand let in).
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
        // once, here (who answers, follow-ups, reply and Hear-out quotes, the selector's recent
        // lines): no standup rounds.
        val conversation = if (me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId)) {
            me.rerere.rikkahub.room.RoomHistory.forOthersTurn(loaded)
        } else {
            loaded
        }
        val config = conversation.roomConfig
        val owner = rooms.ownerName(settings)
        val social = config.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
        // A new round of this job: his messages may cut in on it again.
        settling.remove(conversationId)
        // An aside's line is never what a round answers (it would read as a worker's result).
        val lastUser = me.rerere.rikkahub.room.RoomAside.lastUser(conversation.currentMessages)
        // The standup answers its own (hidden) message, not the owner's last one from yesterday.
        val anchor = lastUser?.takeIf { it.appOrigin == me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN }
            ?: conversation.currentMessages.lastOrNull { RoomProjection.isOwnerTurn(it) }
        val day = LocalDate.now().toString()
        val spent = config.spentToday(day)
        val overBudget = config.overBudget(day)
        // "Everyone, just this once" belongs to this round alone: it is taken here whether it is
        // needed or not (it used to stay until a round was over budget, so it could lift a later
        // day's cap).
        val waived = allowOnce.remove(conversationId)
        if (waived) rooms.updateRoomPresence(conversationId) { it.copy(allowedOnce = false) }
        val capReached = overBudget && !waived
        // A raised hand let in, or "let them continue": the other raised hands stay on offer.
        val extra = forced != null || pendingHops.isNotEmpty()

        var plan: WavePlan.Wake? = null
        val runs: List<RoomEngineRun> = when {
            forced != null -> listOf(forced)
            pendingHops.isNotEmpty() -> emptyList()
            // A worker's result or another app-written message: the host looks at it.
            // The morning standup: every member who speaks unasked posts a short update.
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
                val replyTo = anchor?.annotations?.filterIsInstance<UIMessageAnnotation.RoomTurn>()
                    ?.firstOrNull { it.reason == RoomProjection.REPLY_REASON }
                    ?.addressedBy?.let(::parseId)
                val whisperTo = anchor?.let { RoomProjection.whisperFor(it, host) }
                val lastAgent = RoomFollowUp.lastAgent(conversation.currentMessages, host)
                // B14: his quick burst ("hey" … "Leoni?") is one message: his new message dropped
                // the members that had shown nothing for the earlier one, and this round answers both.
                val at = anchor?.let { mine -> conversation.currentMessages.indexOfFirst { it.id == mine.id } } ?: -1
                val burst = if (at >= 0) me.rerere.rikkahub.room.RoomBurst.of(conversation.currentMessages, at) else listOfNotNull(anchor)
                val burstStart = burst.firstOrNull()?.let { first -> conversation.currentMessages.indexOfFirst { it.id == first.id } } ?: -1
                if (burst.size > 1) Log.i(TAG, "room: ${burst.size} quick messages answered as one")
                // A message to nobody in particular goes on with the member he was just talking to.
                val followUp = if (burstStart <= 0) {
                    null
                } else {
                    RoomFollowUp.target(conversation.currentMessages.subList(0, burstStart), roster, host, names, owner)
                }
                val planned = RoomWavePlanner.plan(
                    WaveInput(
                        text = me.rerere.rikkahub.room.RoomBurst.text(burst),
                        hasAttachments = burst.any { message -> message.parts.any { it !is UIMessagePart.Text } },
                        members = roster,
                        hostId = host,
                        names = names,
                        ownerName = owner,
                        voiceOf = config::voiceOf,
                        replyTo = replyTo,
                        whisperTo = whisperTo,
                        hearOut = anchor?.let(RoomProjection::hearOutFor),
                        capReached = capReached,
                        lastAgent = lastAgent,
                        followUp = followUp,
                        leadFirst = config.leadFirst,
                        social = social,
                    )
                )
                when (planned) {
                    is WavePlan.Ack -> {
                        addHearts(conversationId, planned.heartFor, anchorId = anchor?.id)
                        return true
                    }
                    is WavePlan.Wake -> {
                        plan = planned
                        planned.wakes.map { wake ->
                            RoomEngineRun(
                                wake = wake,
                                note = when {
                                    // A reply quotes what he replied to; "Hear X out" quotes X's dissent.
                                    wake.reason == WakeReason.REPLY || wake.reason == WakeReason.HEAR_OUT ->
                                        replyNote(conversation, anchor, wake.member)
                                    // M7e - a "Decide:" message makes this @everyone wake a blind vote.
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
        if (runs.isEmpty() && pendingHops.isEmpty()) return false

        val chimes = plan?.chimes.orEmpty()
        // N4: a chat room of up to five, or a hello or goodbye in any chat room: no quick call
        // decides for anyone. After the first reply each other member takes its own turn, as itself.
        val greets = plan?.let { p -> (p.wakes + p.chimes).any { it.greeting } } == true
        val openTurns = social && (roster.size <= RoomConfig.SOCIAL_OPEN_MAX || greets)
        // Everyone at once, an unaddressed message that would wake three or more members: a quick
        // check picks the ones with something to add, and the rest sit out (the owner can still
        // let them in).
        val candidates = plan?.takeIf { config.smartPick && !capReached && !openTurns }?.let(RoomWavePlanner::pickCandidates).orEmpty()
        // Lead first (B2): the lead starts at once; one quick call then reads its answer and gives
        // each chime-in an emoji, a line to add or nothing, and only a line costs a model call.
        // "Pick who answers" off, or a chat room's own turns: every chime-in reads the answer and
        // answers or passes itself.
        val reads = config.smartPick && !capReached && !openTurns && chimes.any { it.reason == WakeReason.CHIME }
        val multiAddressed = (runs.map { it.wake } + chimes).count { it.reason == WakeReason.MENTIONED } > 1
        // Nobody starts before the pick.
        val picksFirst = candidates.isNotEmpty()
        // No dead air: the room shows the round the moment the message lands, before the pick
        // and before the preparation (checks, a compaction) that comes before anyone speaks.
        // Its working time is counted from here too.
        val startedAt = now()
        beginPresence(
            conversationId = conversationId,
            anchorId = anchor?.id,
            working = if (picksFirst) emptyList() else runs.map { it.wake.member },
            keepHands = extra,
            capReached = capReached,
            phase = if (picksFirst) RoundPhase.PICKING else RoundPhase.WAVE,
            // A chat room has no "up next": whoever is writing shows as typing.
            upNext = if (picksFirst || social) emptyList() else chimes.filter { !reads || it.reason != WakeReason.CHIME }.map { it.member },
        )

        try {
            startRound(
                conversationId, conversation, host, roster, names, settings, runs, chimes, candidates, reads,
                pendingHops, anchor, capReached, day, spent, extra, multiAddressed, waived, startedAt,
            )
        } catch (stopped: Throwable) {
            // Stopped (or broken) before the round's own clean-up could run, during the pick or
            // the preparation: the presence shown early must not stay "picking" or "thinking".
            rooms.updateRoomPresence(conversationId) { p ->
                if (!p.active) {
                    p
                } else {
                    p.copy(
                        phase = RoundPhase.ENDED,
                        upNext = emptyList(),
                        members = p.members.mapValues { (_, m) ->
                            if (m.live || m.state == MemberState.QUEUED) m.copy(state = MemberState.STOPPED, toolName = null) else m
                        },
                    )
                }
            }
            throw stopped
        }
        return true
    }

    /** The pick (everyone at once), or the lead with its chime-ins' memory lookup alongside, then the round. */
    private suspend fun startRound(
        conversationId: Uuid,
        conversation: Conversation,
        host: Uuid,
        roster: List<Uuid>,
        names: Map<Uuid, String>,
        settings: Settings,
        runs: List<RoomEngineRun>,
        chimes: List<RoomWake>,
        candidates: List<Uuid>,
        reads: Boolean,
        pendingHops: List<HopRequest>,
        anchor: UIMessage?,
        capReached: Boolean,
        day: String,
        spent: RoomSpend,
        extra: Boolean,
        multiAddressed: Boolean,
        waived: Boolean,
        startedAtMs: Long,
    ) {
        if (chimes.isEmpty()) {
            var skipped: List<Uuid> = emptyList()
            val chosen = if (candidates.isNotEmpty()) {
                val picked = pickAnswerers(conversationId, conversation, anchor, candidates, host, names, settings)
                if (picked == null) {
                    runs
                } else {
                    val keep = runs.filter { it.wake.member in picked }
                        .ifEmpty { runs.filter { it.wake.member == host } }
                        .ifEmpty { runs.take(1) }
                    skipped = runs.map { it.wake.member } - keep.map { it.wake.member }.toSet()
                    keep
                }
            } else {
                runs
            }
            runRound(
                conversationId, conversation, host, roster, names, settings, chosen, pendingHops, anchor, capReached, day, spent,
                team = false, skipped = skipped, keepHands = extra, multiAddressed = multiAddressed, waived = waived,
                startedAtMs = startedAtMs,
            )
            return
        }
        coroutineScope {
            // Lead first: the lead (named, replied to, or the host) starts at once. While it
            // writes, the chime-ins' own memories of the message are looked up for the call that
            // reads its answer.
            val leadFirst = LeadFirstPlan(runs.single().wake.member, chimes, reads = reads)
            if (reads) {
                val chimeIns = chimes.filter { it.reason == WakeReason.CHIME }.map { it.member }
                leadFirst.privateHits = async { privateHits(conversationId, chimeIns, anchor) }
            }
            try {
                runRound(
                    conversationId, conversation, host, roster, names, settings, runs, pendingHops, anchor, capReached, day, spent,
                    team = false, leadFirst = leadFirst, keepHands = extra, multiAddressed = multiAddressed, waived = waived,
                    startedAtMs = startedAtMs,
                )
            } finally {
                leadFirst.privateHits?.cancel()
            }
        }
    }

    /** The room's fast model and its provider, when one is set and on (the pick needs it). */
    private fun fastModel(settings: Settings): Pair<Model, ProviderSetting>? {
        val model = settings.findModelById(settings.fastModelId) ?: return null
        val provider = model.findProvider(settings.providers)?.takeIf { it.enabled } ?: return null
        return model to provider
    }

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
            .takeLast(PICK_CONTEXT_MESSAGES)
            .map { msg ->
                val who = if (msg.role == MessageRole.USER) owner else names[msg.speakerId ?: host].orEmpty()
                who to msg.toText()
            }

    /** Who remembers something about [anchor] that the others don't (nobody, on a failure). */
    private suspend fun privateHits(conversationId: Uuid, members: List<Uuid>, anchor: UIMessage?): Map<Uuid, Int> {
        val message = anchor?.toText()?.takeIf { it.isNotBlank() } ?: return emptyMap()
        return try {
            rooms.privateHitsFor(conversationId, members, message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room private recall failed; choosing without it", failure)
            emptyMap()
        }
    }

    /**
     * The members a quick fast-model check picks to answer [anchor], or null to let everyone
     * answer (no fast model, a timeout, an unreadable answer).
     */
    private suspend fun pickAnswerers(
        conversationId: Uuid,
        conversation: Conversation,
        anchor: UIMessage?,
        candidates: List<Uuid>,
        host: Uuid,
        names: Map<Uuid, String>,
        settings: Settings,
    ): Set<Uuid>? {
        val message = anchor?.toText()?.takeIf { it.isNotBlank() } ?: return null
        val (model, provider) = fastModel(settings) ?: return null
        val owner = rooms.ownerName(settings)
        val roles = settings.assistants.associate { it.id to it.roomRole }
        // Who remembers something about this that the others don't: the pick prefers them.
        val privateHits = privateHits(conversationId, candidates, anchor)
        val prompt = RoomSelector.prompt(
            ownerName = owner,
            message = message,
            recent = recentBefore(conversation, anchor, host, names, owner),
            candidates = candidates.map { id ->
                RoomSelector.Candidate(
                    names[id].orEmpty(),
                    roles[id].orEmpty(),
                    conversation.roomConfig.voiceOf(id),
                    privateHits = privateHits[id] ?: 0,
                )
            },
        )
        val raw = try {
            withTimeoutOrNull(PICK_TIMEOUT_MS) {
                engine.providerManager.getProviderByType(provider).generateBackgroundText(
                    source = "room_pick",
                    conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel).copy(maxTokens = PICK_TOKENS),
                ).message.toText()
            }
        } catch (cancelled: CancellationException) {
            // The round ended first (the lead was stopped): nothing to pick for.
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room pick failed; everyone answers", failure)
            null
        } ?: return null
        val byName = candidates.associateBy { names[it].orEmpty() }.filterKeys { it.isNotBlank() }
        return RoomSelector.preferPrivate(RoomSelector.parse(raw, byName), privateHits)
    }

    /**
     * B2: the one quick call after [lead]'s answer, on the fast model, else the lead's own
     * ([roomReadModel]). It reads the answer and says, for each of [chimeIns], an emoji, one line
     * to add, or nothing ([RoomSelector.afterLead]). Null when it decided nothing (no model, a
     * blank answer to read, a timeout, a failure, an unreadable answer): B3, that is never "everyone
     * stayed quiet", and each chime-in decides in its own turn instead.
     */
    private suspend fun readAfterLead(
        conversationId: Uuid,
        conversation: Conversation,
        anchor: UIMessage?,
        lead: MemberTurnResult,
        chimeIns: List<Uuid>,
        host: Uuid,
        names: Map<Uuid, String>,
        settings: Settings,
        privateHits: Map<Uuid, Int>,
    ): AfterLead? {
        val nothing: AfterLead? = null
        val answer = lead.text.takeIf { it.isNotBlank() } ?: return nothing
        // The model the lead really answered with (a failover may have changed it), else its own.
        val leadModelId = lead.messageId
            ?.let { id -> engine.getConversationFlow(conversationId).value.currentMessages.firstOrNull { it.id == id }?.modelId }
            ?: conversation.roomConfig.modelOf(lead.member)
            ?: settings.getAssistantById(lead.member)?.chatModelId
            ?: settings.chatModelId
        val reader = roomReadModel(settings, leadModelId) ?: return nothing
        val owner = rooms.ownerName(settings)
        val roles = settings.assistants.associate { it.id to it.roomRole }
        val prompt = RoomSelector.readPrompt(
            ownerName = owner,
            message = anchor?.toText().orEmpty(),
            leadName = names[lead.member].orEmpty(),
            leadAnswer = answer,
            recent = anchor?.let { recentBefore(conversation, it, host, names, owner) }.orEmpty(),
            candidates = chimeIns.map { id ->
                RoomSelector.Candidate(names[id].orEmpty(), roles[id].orEmpty(), conversation.roomConfig.voiceOf(id), privateHits[id] ?: 0)
            },
        )
        val raw = try {
            withTimeoutOrNull(reader.timeoutMs) {
                engine.providerManager.getProviderByType(reader.provider).generateBackgroundText(
                    source = "room_read",
                    conversationId = conversationId.toString(),
                    providerSetting = reader.provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(reader.model, reader.reasoning).copy(maxTokens = reader.maxTokens),
                ).message.toText()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room read after the lead failed; each member decides in its own turn", failure)
            null
        } ?: return nothing.also { Log.w(TAG, "room read after the lead gave nothing in time; each member decides in its own turn") }
        val takes = RoomSelector.parseTakesOrNull(raw, chimeIns.associateWith { names[it].orEmpty() }.filterValues { it.isNotBlank() }, owner)
            ?: return nothing.also { Log.w(TAG, "room read after the lead was unreadable; each member decides in its own turn") }
        return RoomSelector.afterLead(chimeIns, takes, privateHits)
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
            capReached = false, day = day, spent = conversation.roomConfig.spentToday(day), team = true,
        )
    }

    /**
     * The round's presence, from scratch: who works, who sits this one out, what is up next.
     * A member waiting on an approval keeps showing it; [keepHands] keeps the other raised hands
     * (and the members the pick left out) on offer when one of them was let in.
     */
    private fun beginPresence(
        conversationId: Uuid,
        anchorId: Uuid?,
        working: List<Uuid>,
        skipped: List<Uuid> = emptyList(),
        keepHands: Boolean,
        capReached: Boolean,
        phase: RoundPhase,
        upNext: List<Uuid> = emptyList(),
    ) {
        rooms.updateRoomPresence(conversationId) { previous ->
            val sameRound = previous.anchorId == anchorId && previous.active
            val kept = previous.members.filterValues { p ->
                p.state == MemberState.NEEDS_YOU ||
                    (keepHands && p.state == MemberState.PASSED && (p.gist != null || p.skipped))
            }
            RoomPresence(
                anchorId = anchorId,
                members = kept - working.toSet() +
                    skipped.associateWith { MemberPresence(MemberState.PASSED, sinceMs = now(), skipped = true) } +
                    working.associateWith { id ->
                        val since = previous.members[id]?.takeIf { sameRound && it.state == MemberState.THINKING }?.sinceMs
                        MemberPresence(MemberState.THINKING, sinceMs = since ?: now())
                    },
                phase = phase,
                startedAtMs = if (sameRound) previous.startedAtMs else now(),
                budgetStop = capReached,
                upNext = upNext,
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
        spent: RoomSpend,
        team: Boolean,
        /** Members the round's pick left out: shown as sitting this one out. */
        skipped: List<Uuid> = emptyList(),
        /** Lead first: who reads the lead's answer next. */
        leadFirst: LeadFirstPlan? = null,
        /** The other raised hands stay on offer (a hand let in, "let them continue"). */
        keepHands: Boolean = false,
        /** Several members were named: their answers are compared like a wave's. */
        multiAddressed: Boolean = runs.count { it.wake.reason == WakeReason.MENTIONED } > 1,
        /** "Everyone, just this once": today's cap does not stop this round's later turns either. */
        waived: Boolean = false,
        /** When this round began (a team task's step: its own start, not the task's). */
        startedAtMs: Long = now(),
    ): me.rerere.rikkahub.room.RoundOutcome? {
        val config = conversation.roomConfig
        val owner = rooms.ownerName(settings)
        // A chat room has no raised hands, standing card, split check or minutes. N4: and no queue
        // on screen: every reply streams as it comes, staggered, while its member shows as typing.
        val social = config.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
        val stagger = me.rerere.rikkahub.room.RoomStagger()
        beginPresence(
            conversationId = conversationId,
            anchorId = anchor?.id,
            working = runs.map { it.wake.member },
            skipped = skipped,
            keepHands = keepHands,
            capReached = capReached,
            phase = RoundPhase.WAVE,
            upNext = if (social) emptyList() else leadFirst?.upcoming().orEmpty(),
        )

        // His cut-in, for the call after the lead (the engine sees it only between phases).
        val cutIn = CompletableDeferred<Unit>()
        rooms.roomPrepareWave(conversationId, host)
        val deadline = turnDeadlineFrom(SystemClock.elapsedRealtime())
        val committed = mutableListOf<CommittedReply>()
        val committedLock = Any()
        val roundUsage = mutableListOf<UIMessage>()
        val firstVisible = ConcurrentHashMap<Uuid, Long>()
        /** Each member's current turn (what it has on screen). */
        val turns = ConcurrentHashMap<Uuid, RoomMemberTurn>()
        /** Members writing a held reply right now (B14: his follow-up lets them finish). */
        val writingHeld: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

        fun publishUpNext(queued: List<Uuid>, ready: Uuid?) {
            val next = if (social) emptyList() else (queued + leadFirst?.upcoming().orEmpty()).distinct()
            rooms.updateRoomPresence(conversationId) { p ->
                if (p.upNext == next && p.readyNext == ready) p else p.copy(upNext = next, readyNext = ready)
            }
        }
        // One reply on screen at a time; a team task's steps show as they work (they are tool
        // work, posted in any case).
        val reveal = RoomRevealQueue(onChange = { queued, ready -> publishUpNext(queued, ready) })

        /**
         * How a member's reply may reach the screen; null = straight away (team steps). A chat room
         * streams every reply live, side by side, past the stagger ([RoomStagger]): none is held
         * for a one-at-a-time reveal.
         */
        fun streamFor(request: RoomEngineRun): RoomRevealQueue.Stream? {
            if (team) return null
            if (social) return RoomRevealQueue.Stream.LIVE
            val reason = request.wake.reason
            return when {
                // It read the lead's answer (or, the lead's comeback, the push back; an answer to a
                // dissenter's case, the case): shown whole, after it, and only if it is not a
                // repeat or a 👍.
                reason == WakeReason.CHIME || reason == WakeReason.COMEBACK || reason == WakeReason.HEAR_OUT_REPLY ->
                    RoomRevealQueue.Stream.HELD
                reason == WakeReason.MENTIONED && request.kind == RoomMemberTurn.Kind.HOP -> RoomRevealQueue.Stream.HELD
                // Everyone at once: the first to speak streams, the rest follow one at a time.
                reason == WakeReason.WAVE || reason == WakeReason.EVERYONE || reason == WakeReason.STANDUP ||
                    reason == WakeReason.REACT || (reason == WakeReason.MENTIONED && multiAddressed) -> RoomRevealQueue.Stream.FIRST_ONLY
                else -> RoomRevealQueue.Stream.LIVE
            }
        }

        /**
         * Lead first, once [lead] has answered: the one call reads the answer (B2). Its emoji land
         * on the answer at once, a line past the cap waits as a raised hand, the rest sit this one
         * out; only the members with a line go on, each with its line ([RoomLeadFirst.after]).
         * The owner cutting in while it runs ends the wait at once: nothing lands, nobody goes on
         * (they would answer the old message), and the round makes way for his new one. Null when
         * the call decided nothing (B3): then each chime-in reads the answer and decides itself.
         */
        suspend fun readAfter(plan: LeadFirstPlan, lead: MemberTurnResult): Map<Uuid, String>? {
            val chimeIns = plan.waiting.filter { it.reason == WakeReason.CHIME }.map { it.member }.filter { it != plan.lead }
            var cut = false
            val read = coroutineScope {
                val reading = async {
                    val hits = try {
                        plan.privateHits?.await().orEmpty()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "room private recall failed; reading without it", failure)
                        emptyMap()
                    }
                    readAfterLead(conversationId, conversation, anchor, lead, chimeIns, host, names, settings, hits)
                }
                select<AfterLead?> {
                    reading.onAwait { it }
                    cutIn.onAwait {
                        cut = true
                        null
                    }
                }.also { reading.cancel() }
            }
            if (cut) return emptyMap()
            if (read == null) return null
            // G2: each emoji lands on what it answers: the lead's answer, or his own message (a 👋 back).
            if (read.reactions.isNotEmpty()) {
                engine.updateConversationState(conversationId) { current ->
                    read.reactions.entries.fold(current) { next, (member, emoji) ->
                        val target = (if (member in read.onOwner) anchor?.id else null) ?: lead.messageId
                        if (target == null) {
                            next
                        } else {
                            next.updateRoomMessage(target) { message ->
                                message.copy(annotations = message.annotations.withReaction(Reaction(emoji, member.toString(), kind = "react")))
                            }
                        }
                    }
                }
            }
            rooms.updateRoomPresence(conversationId) { it.read(read, now()) }
            plan.pushBacks = read.pushBacks
            return read.adds
        }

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
         * this member's local-model slot (waiting would deadlock), or the round's deadline.
         */
        suspend fun compactForOverflowRetry(member: Uuid, failed: RoomMemberTurn): Boolean {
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
            override val agentTalk: Boolean = config.agentTalk && !team && runs.none { it.wake.reason == WakeReason.WHISPER }

            override fun budgetAllows(): Boolean {
                if (waived) return true
                val cap = config.capUsd ?: return true
                val roundUsd = roundCost(roundUsage, settings)
                return spent.usd + roundUsd < cap
            }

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

            // The comeback ends the exchange: it hands nothing on, and a push back does not also
            // ask the lead by name. A chat room's comeback is just talk.
            override fun detect(result: MemberTurnResult): HopDetection {
                val detected = RoomLeadFirst.handsOn(
                    result,
                    RoomHop.detect(result.text, result.member, roster, names, owner),
                    leadFirst?.lead,
                    leadFirst?.pushBacks.orEmpty(),
                    social = social,
                )
                // A chat room: a member who answered after reading it ("Leonie, you?" in the first
                // reply, then Leonie's own turn) is not asked it a second time.
                val source = result.messageId
                if (social && detected is HopDetection.Hop && source != null && turns[detected.target]?.read(source) == true) {
                    return HopDetection.None
                }
                return detected
            }

            override fun reactors(waveResults: List<MemberTurnResult>): List<Uuid> =
                roomReactors(config.reactRound, team, runs, waveResults, social)

            // Only its thinking on screen: a correction still drops it (its thinking stays, stopped).
            // B14: a held reply (it read the lead's answer and is being written, shown when done)
            // is not killed by his follow-up: it finishes, and his new message gets its own round.
            override fun hasShown(member: Uuid): Boolean = turns[member]?.wordsShown() == true || member in writingHeld

            override suspend fun nextPhase(results: List<MemberTurnResult>): List<RoomEngineRun> {
                val plan = leadFirst ?: return emptyList()
                if (plan.waiting.isEmpty()) {
                    // B3: the chime-ins are done; a push back on screen gets the lead's one
                    // comeback, by name. His cutting in drops it, as it drops the read; so does
                    // "Agents can talk to each other" being off.
                    if (cutIn.isCompleted || !agentTalk) return emptyList()
                    val comeback = RoomLeadFirst.comeback(plan.lead, plan.pushBacks, results, used = plan.comebackUsed)
                        ?: return emptyList()
                    plan.comebackUsed = true
                    if (!social) reveal.join(comeback.wake.member, streamFor(comeback) ?: RoomRevealQueue.Stream.HELD)
                    publishUpNext(reveal.upNext(), reveal.readyNext())
                    return listOf(comeback)
                }
                val lead = results.lastOrNull { it.member == plan.lead }
                var lines: Map<Uuid, String>? = null
                var rest: List<RoomWake> = emptyList()
                var next: RoomLeadFirst.Next? = null
                if (lead != null && RoomLeadFirst.readsAfter(plan.reads, lead, plan.waiting, plan.lead)) {
                    // A member he named never waits on the call: it goes now, the chime-ins after it.
                    val named = RoomLeadFirst.beforeRead(plan.waiting)
                    if (named.isNotEmpty()) {
                        rest = plan.waiting - named.toSet()
                        next = RoomLeadFirst.after(plan.lead, lead, named, lines = null)
                    } else {
                        lines = readAfter(plan, lead)
                    }
                }
                val decided = next ?: RoomLeadFirst.after(plan.lead, lead, plan.waiting, lines, plan.pushBacks)
                val runsNow = when (decided) {
                    is RoomLeadFirst.Next.Chime -> {
                        plan.waiting = rest
                        // Held from the start, so "up next" never blinks while they begin (a chat room
                        // holds none: they all stream as they come).
                        if (!social) decided.runs.forEach { reveal.join(it.wake.member, streamFor(it) ?: RoomRevealQueue.Stream.HELD) }
                        decided.runs
                    }
                    is RoomLeadFirst.Next.NewLead -> {
                        Log.i(TAG, "room lead failed or stayed silent; the next member leads")
                        plan.lead = decided.run.wake.member
                        plan.waiting = decided.rest
                        listOf(decided.run)
                    }
                    RoomLeadFirst.Next.Done -> {
                        plan.waiting = emptyList()
                        emptyList()
                    }
                }
                publishUpNext(reveal.upNext(), reveal.readyNext())
                return runsNow
            }

            override suspend fun runMember(request: RoomEngineRun): MemberTurnResult {
                val first = runTurn(request)
                // A host answering alone that said PASS would leave him with no answer at all: once
                // more, told nobody else will answer (not once he has written again).
                val again = RoomPass.answerAlone(request.wake)?.takeIf { first.outcome == TurnOutcome.Passed && !cutIn.isCompleted }
                val result = if (again == null) {
                    first
                } else {
                    Log.i(TAG, "room host passed with nobody else to answer; it answers again")
                    runTurn(request.copy(wake = again))
                }
                // D5: a pass leaves no message here, so it is kept on his message for the others' history.
                if (!team && (result.outcome == TurnOutcome.Passed || result.outcome is TurnOutcome.RaisedHand)) {
                    markPassed(conversationId, result.member, anchor)
                }
                return result
            }

            suspend fun runTurn(request: RoomEngineRun): MemberTurnResult {
                val member = request.wake.member
                val stream = streamFor(request)
                // A chat room's replies never wait in the one-at-a-time queue.
                val queued = stream != null && !social
                if (queued) reveal.join(member, stream!!)
                if (queued && stream == RoomRevealQueue.Stream.HELD) writingHeld += member
                var visible = false
                // A chat room: words the stagger held back show a moment later even while the
                // model is quiet (no new chunk to ask again with).
                val staggerPoll = if (social && stream != null) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
                        while (!stagger.hasStarted(member)) {
                            delay(STAGGER_POLL_MS)
                            if (stagger.waitMs(member) == 0L) {
                                try {
                                    turns[member]?.flush()
                                } catch (failure: Exception) {
                                    if (failure is CancellationException) throw failure
                                    Log.w(TAG, "room stagger: showing held words failed", failure)
                                }
                            }
                        }
                    }
                } else {
                    null
                }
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
                        mayShow = when {
                            stream == null -> ({ true })
                            social -> ({ stagger.tryStart(member) })
                            else -> ({ reveal.mayStream(member) })
                        },
                        showsThinking = RoomVisibility.showsThinking(stream, request.wake.reason),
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
                            // No usable model, provider off: say so, as the one-at-a-time rooms do.
                            val who = names[member]?.ifBlank { null } ?: "A member"
                            engine.addError(IllegalStateException("$who: ${failure.message ?: failure.javaClass.simpleName}", failure), conversationId)
                            return MemberTurnResult(member, request.wake, TurnOutcome.Failed(failure))
                        } finally {
                            // Paid for even when stopped: today's spend counts it the moment the
                            // turn ends, not when the whole round does (a process death mid-round
                            // lost it). The round keeps its own list for the record and the cap.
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
                        if (!compactForOverflowRetry(member, turn)) {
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
                    // Waited out, so a poller already asking again never writes after the reply settles.
                    staggerPoll?.cancelAndJoin()
                    // One reply on screen at a time: a held reply waits here for its turn, so it is
                    // compared with every reply shown before it (two finishing together included).
                    // Its face is lit as the next reply only when it will show as words. A chat
                    // room's reply that has not shown yet (a short one) only waits for the stagger.
                    if (stream != null) {
                        val speaks = turn.failure == null && turn.parkedToolIds().isEmpty() &&
                            RoomCommit.speaks(
                                RoomMindChange.answer(request.wake.reason, turn.finalText(), names[member].orEmpty()),
                                turn.usedTools(),
                                RoomCommit.judged(request.wake),
                                names[member].orEmpty(),
                                names,
                                keepsAgreement = social,
                            )
                        if (queued) {
                            reveal.awaitTurn(member, ready = speaks)
                        } else if (speaks && !turn.wordsShown()) {
                            stagger.awaitStart(member)
                        }
                    }
                    val (result, shown) = settle(conversationId, turn, request, names, owner, committed, committedLock, multiAddressed, anchor?.id, social)
                    visible = shown
                    if (shown) firstVisible.putIfAbsent(member, now())
                    return result.copy(firstVisibleAtMs = firstVisible[member])
                } finally {
                    staggerPoll?.let { poll -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { poll.cancelAndJoin() } }
                    writingHeld -= member
                    if (queued) reveal.done(member, visible)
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
                // One dropped before it ran never reached its own clean-up.
                if (result.outcome == TurnOutcome.Stopped) reveal.done(result.member, shown = false)
                val state = when (val outcome = result.outcome) {
                    TurnOutcome.Spoke, TurnOutcome.Duplicate -> MemberState.DONE
                    TurnOutcome.Passed -> MemberState.PASSED
                    is TurnOutcome.RaisedHand -> MemberState.PASSED
                    TurnOutcome.Reacted -> MemberState.REACTED
                    TurnOutcome.Parked -> MemberState.NEEDS_YOU
                    is TurnOutcome.Failed -> MemberState.FAILED
                    TurnOutcome.Stopped -> MemberState.STOPPED
                }.also { if (result.outcome is TurnOutcome.Failed) Log.w(TAG, "room member failed", (result.outcome as TurnOutcome.Failed).error) }
                val mine = turns[result.member]?.ownIds().orEmpty()
                rooms.updateRoomPresence(conversationId) { p ->
                    p.with(result.member) { old ->
                        MemberPresence(
                            state = state,
                            // A held reply was written whole at the end: its ids come from the turn.
                            messageIds = old?.messageIds.orEmpty().ifEmpty { turns[result.member]?.shownIds()?.toList().orEmpty() },
                            sinceMs = now(),
                            gist = (result.outcome as? TurnOutcome.RaisedHand)?.gist,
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
        // A chat room: two member-to-member turns per message, free (he is never asked to let them go on).
        val guard = continueGuards.guardFor(
            conversationId,
            continuing = pendingHops.isNotEmpty(),
            budget = if (social) RoomConfig.SOCIAL_HOPS else RoomConfig.MAX_HOPS,
        )
        var outcome: me.rerere.rikkahub.room.RoundOutcome? = null
        try {
            outcome = engine.run(wave = runs, guard = guard, pendingHops = pendingHops)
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
                            RoomMemberOutcome(
                                member = result.member.toString(),
                                outcome = outcomeWire(result.outcome),
                                gist = (result.outcome as? TurnOutcome.RaisedHand)?.gist,
                            )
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
                upNext = emptyList(),
                readyNext = null,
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
            "room wave: ${results.size} turn(s), spoke=${spoke.size}, hops=${guard.hopsUsed}, " +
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
     * Settles a finished member turn: what goes on screen, what folds, what becomes an emoji.
     * Runs when it is the member's turn to be shown, so the replies already shown are final.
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
        /** A chat room: a "PASS: <line>" or a chime-in's unspoken line is a plain pass, never a raised hand. */
        social: Boolean = false,
    ): Pair<MemberTurnResult, Boolean> {
        val member = turn.member
        val wake = request.wake
        val selfName = names[member].orEmpty()
        // A second turn may open with "CHANGED: <earlier view>" (C2): nobody sees or reads that
        // opening; the reply keeps the view instead, and is judged by what follows it. One that is
        // only its marker concedes with a 👍 (a comeback, an answer to a dissenter's case) or, in
        // the react round, posts its view as plain words.
        val read = RoomMindChange.read(wake.reason, turn.finalText(), selfName)
        val marker = read.marker
        val unmark: (UIMessage) -> UIMessage = { RoomMindChange.stamped(it, marker, selfName, read.viewOnly) }
        val text = read.text.trim()
        // A react-round change its own reply will not carry (a 👍, only its view, a pass) is marked
        // on its blind answer instead.
        val reactChange = marker != null && wake.reason == WakeReason.REACT
        val markBlind: (Conversation) -> Conversation = { current ->
            val first = RoomMindChange.firstAnswer(current.currentMessages, anchorId, member, current.roomHostId ?: current.assistantId)
            if (first == null) current else current.updateRoomMessage(first.id, RoomMindChange::changedLater)
        }
        turn.failure?.let { failure ->
            // As in a 1:1 chat, the words it wrote before it failed show, marked failed.
            val revealed = !turn.wordsShown() && turn.revealFailed(unmark)
            if (marker != null) {
                engine.updateConversationState(conversationId) { current ->
                    val clean = turn.ownIds().fold(current) { next, id -> next.updateRoomMessage(id, unmark) }
                    if (reactChange && read.viewOnly) markBlind(clean) else clean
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
        // A chime-in is judged like a hand-off from the lead: PASS is allowed, "agreed" or an
        // emoji becomes a reaction on the lead's answer, and a repeat folds under the reply it
        // repeats.
        val judged = RoomCommit.judged(wake)
        // A push back keeps its own bubble: folded as a repeat, a disagreement would read "agrees".
        // A chat room never folds: its replies are on screen as they stream, and two friends
        // saying the same warm thing is chat, not a repeat.
        val mayFold = request.stance != RoomDissent.PUSH_BACK && !social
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
        )
        // Said again in other words: the meaning-level check, before anyone sees it.
        val decision = if (lexical == CommitDecision.Post && mayFold && own.isNotEmpty() && !turn.usedTools() && comparable(judged, multiAddressed)) {
            semanticRepeat(text, member, snapshot, names.values + owner)?.let { CommitDecision.Duplicate(it) } ?: lexical
        } else {
            lexical
        }
        return when (decision) {
            CommitDecision.Post -> {
                if (own.isEmpty()) return MemberTurnResult(member, wake, RoomLeadFirst.silence(wake, request.note)) to false
                // Words not on screen yet arrive now: they type in at reading pace, the member's
                // face at work, while it still holds the floor (the next reply waits its turn).
                val typing = turn.heldIds()
                val typeInMs = if (typing.isEmpty()) 0L else RoomRevealQueue.typeInMs(text.length, rooms.reducedMotion())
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
                // A chime-in given a line records it (add or push back): the lone dissent and the
                // later rounds read it from the transcript.
                turn.reveal(
                    edit = { unmark(RoomDissent.stamped(it, request.stance, request.note)) },
                    then = { if (reactChange && read.viewOnly) markBlind(it) else it },
                )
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
                    reason = "duplicate",
                    target = target.toString(),
                    blind = !turn.read(target),
                )
                turn.reveal(
                    edit = { message ->
                        val clean = unmark(message)
                        clean.copy(annotations = clean.annotations.filterNot { it is UIMessageAnnotation.RoomTurn } + mark)
                    },
                    then = { current ->
                        val agreed = current.updateRoomMessage(target) { message ->
                            message.copy(
                                annotations = message.annotations.withReaction(
                                    Reaction(RoomCommit.AGREE_EMOJI, member.toString(), kind = "dup", messageId = lastId?.toString())
                                )
                            )
                        }
                        if (reactChange) markBlind(agreed) else agreed
                    },
                )
                MemberTurnResult(member, wake, TurnOutcome.Duplicate, lastId, text) to true
            }
            CommitDecision.Silent -> {
                hide(conversationId, turn)
                if (reactChange) engine.updateConversationState(conversationId, markBlind)
                // A chime-in given a line that then passed: its line waits as a raised hand.
                MemberTurnResult(member, wake, if (social) TurnOutcome.Passed else RoomLeadFirst.silence(wake, request.note)) to false
            }
            is CommitDecision.RaiseHand -> {
                hide(conversationId, turn)
                if (reactChange) engine.updateConversationState(conversationId, markBlind)
                MemberTurnResult(member, wake, if (social) TurnOutcome.Passed else TurnOutcome.RaisedHand(decision.gist)) to false
            }
            is CommitDecision.React -> {
                hide(conversationId, turn)
                val target = decision.targetId ?: anchorId
                if (target != null || reactChange) {
                    engine.updateConversationState(conversationId) { current ->
                        val reacted = if (target == null) {
                            current
                        } else {
                            current.updateRoomMessage(target) { message ->
                                message.copy(
                                    annotations = message.annotations.withReaction(
                                        Reaction(decision.emoji, member.toString(), kind = decision.kind)
                                    )
                                )
                            }
                        }
                        if (reactChange) markBlind(reacted) else reacted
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

    /** A pass, raised hand or reaction: what it showed goes; a host's thinking stays as a finished card. */
    private fun hide(conversationId: Uuid, turn: RoomMemberTurn) {
        if (turn.shownIds().isNotEmpty()) engine.updateConversationState(conversationId) { turn.withdraw(it) }
    }

    /**
     * D5: [member] passed on his [anchor]. Nothing of the turn stays on screen, so the pass is kept
     * on his message (a "pass" reaction the chat does not draw) for every member's history.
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

    /** What a reply quotes: the message he swiped (A7), else the member's latest; "Hear X out", X's latest. */
    private fun replyNote(conversation: Conversation, anchor: UIMessage?, member: Uuid): String? =
        RoomProjection.repliedText(anchor, conversation.currentMessages, member)?.take(REPLY_NOTE)

    /**
     * Adds [messages]' usage to today's room spend. A round's turns come through here one by one,
     * each as it ends (runTurn's finally), and the round itself adds nothing. A resumed member
     * turn, a regenerate, an "ask as" and a sequential room's turns go through this too: they used
     * to add nothing, so a room past its daily cap kept spending. Only the tokens of a message
     * whose model has no price count toward the unpriced allowance.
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
        TurnOutcome.Passed, is TurnOutcome.RaisedHand -> "passed"
        TurnOutcome.Reacted -> "reacted"
        TurnOutcome.Duplicate -> "agreed"
        TurnOutcome.Parked -> "parked"
        is TurnOutcome.Failed -> "failed"
        TurnOutcome.Stopped -> "stopped"
    }

    private fun parseId(raw: String): Uuid? = try {
        Uuid.parse(raw)
    } catch (notAnId: IllegalArgumentException) {
        null
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val REPLY_NOTE = 80

        /** A chat room: how often a reply the stagger held back asks again to show. */
        const val STAGGER_POLL_MS = 100L

        /** Wakes whose replies are compared with the round's earlier ones ([RoomCommit]'s set). */
        val COMPARED_WAKES = setOf(WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.ADDRESSED, WakeReason.INVITED)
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

/**
 * The react round (room setting, off by default): two or more members answered a message to
 * everyone, so each reads the others' answers and reacts once. Never in a team task, and never
 * on a Decide: the vote is blind, and reactions would add votes cast after reading the others.
 * Never in a chat room ([social]) or on a hello or goodbye: its "say where you disagree" is a
 * work room's review, not a group chat's.
 */
internal fun roomReactors(
    reactRound: Boolean,
    team: Boolean,
    runs: List<RoomEngineRun>,
    waveResults: List<MemberTurnResult>,
    social: Boolean = false,
): List<Uuid> {
    if (!reactRound || team || social || runs.any { it.note == me.rerere.rikkahub.room.RoomDecide.NOTE || it.wake.greeting }) return emptyList()
    val answered = waveResults
        .filter { it.outcome == TurnOutcome.Spoke && (it.wake.reason == WakeReason.WAVE || it.wake.reason == WakeReason.EVERYONE) }
        .map { it.member }
        .distinct()
    return if (answered.size >= 2) answered else emptyList()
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

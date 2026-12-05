package me.rerere.rikkahub.service.chat

import android.os.SystemClock
import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.isTurnExpired
import me.rerere.rikkahub.data.ai.turnDeadlineFrom
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomRoundRunner
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.WakeReason

/** Same tag value as the pre-split ChatService code so logcat continuity is kept. */
private const val TAG = "ChatService"

/**
 * audit/rooms P3 - the glue between a room's plan and the ordinary turn engine.
 *
 * Everything decision-shaped lives in `room/` (scheduler, mention parser, pass rules, preamble)
 * and is unit-tested without Android. This class only:
 *
 *  - decides whether a conversation gets a round at all (room? headless? two members?);
 *  - builds the roster/names from settings;
 *  - runs [RoomRoundRunner] against the real [RoomHost.handleMessageComplete];
 *  - persists a pass marker in the transcript.
 *
 * Headless senders (cron, Telegram, browser, sub-agent, workflow) are refused here rather than
 * in the scheduler: they must keep driving the host with exactly one turn, because a scheduled
 * job that fans out to six agents spends six times the tokens for an audience of nobody.
 */
internal class ChatRoomRoundController(private val engine: RoomHost, private val rooms: ChatRoomOrchestrator) {

    private val runner = RoomRoundRunner()

    /**
     * Resolved lazily: ChatService builds this controller, and the store
     * needs the database the service already holds. A missing binding degrades to "no board", so a
     * round still runs instead of failing on a DI edge.
     */
    private val roomTaskStore: me.rerere.rikkahub.room.RoomTaskStore? by lazy {
        runCatching {
            org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.room.RoomTaskStore>()
        }.onFailure { error ->
            Log.w(TAG, "room board unavailable: ${error.message}", error)
        }.getOrNull()
    }

    /**
     * The name a nameless member has in the room (his UI's "Default assistant"), read each round so a
     * language change is seen at once; mentions route over it and over the English one.
     */
    private val defaultMemberName: String
        get() = RoomText.useDefaultMemberName(
            runCatching {
                org.koin.java.KoinJavaComponent.getKoin().get<android.content.Context>().getString(me.rerere.rikkahub.R.string.assistant_page_default_assistant)
            }.onFailure { error -> Log.w(TAG, "default member name unavailable: ${error.message}", error) }
                .getOrDefault(RoomText.DEFAULT_MEMBER_NAME_EN),
        )

    /**
     * Runs a round when [conversation] is a room. Returns true when a round was started, so the
     * caller knows NOT to run the ordinary single turn afterwards.
     */
    suspend fun runIfRoom(conversationId: Uuid, conversation: Conversation): Boolean {
        val mode = conversation.roomMode
        val host = conversation.roomHostId ?: conversation.assistantId
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        // The names the room shows: "@Default assistant" reaches the nameless member.
        val names = RoomText.memberNames(settings.assistants, defaultMemberName)

        // A deleted assistant cannot be woken (no name, no model), so it
        // used to be skipped silently while the settings sheet kept listing it and the room
        // claimed a size it did not have. Prune on the round start, which is the first moment the
        // roster is read anyway, and persist so the sheet agrees with the transcript.
        val participants = RoomScheduler.pruneMembers(host, conversation.participants, names)
        if (participants != conversation.participants) {
            Log.i(
                TAG,
                "room round: pruned ${conversation.participants.size - participants.size} " +
                    "member(s) that no longer exist",
            )
            persistParticipants(conversationId, participants)
        }
        val roster = RoomScheduler.members(host, participants)
        // One gate for all three refusals, unit-tested (RoomScheduler.shouldRun): not a room,
        // a headless sender, or a roster that is really a 1:1 chat.
        // Only an unattended run (no one to ask) is refused: a Telegram chat bound to the room
        // has its owner right there, with approval prompts.
        val unattended = HeadlessConversations.isHeadless(conversationId) && HeadlessConversations.shouldAutoApprove(conversationId)
        if (!RoomScheduler.shouldRun(mode, unattended, roster.size)) {
            return false
        }
        // The newest message a round answers; an aside's line never is.
        val lastUser = me.rerere.rikkahub.room.RoomAside.lastUser(conversation.currentMessages)
        val userText = lastUser?.toText().orEmpty()
        // Close out finished workers before anyone speaks, or a member
        // would plan its turn against a board that still says "claimed" for work already done.
        reconcileWorkers()

        // Everyone answers at once (the room's switch; on by default).
        val lastOwner = conversation.currentMessages.lastOrNull { me.rerere.rikkahub.room.RoomProjection.isOwnerTurn(it) }
        val whispered = lastOwner != null && lastUser === lastOwner &&
            me.rerere.rikkahub.room.RoomProjection.whisperFor(lastOwner, host) != null
        val standup = lastUser?.appOrigin == me.rerere.rikkahub.room.RoomDaily.STANDUP_ORIGIN
        // "Hear X out" has its own plan (X's case, then one answer each) in the everyone-at-once engine.
        val hearOut = lastUser != null && me.rerere.rikkahub.room.RoomProjection.hearOutFor(lastUser) != null
        // A helper's result goes back to the member that sent it, as the everyone-at-once engine routes it.
        val workerResult = lastUser != null && lastUser.parts.any { it is me.rerere.ai.ui.UIMessagePart.SubAgentResult }
        if (conversation.roomConfig.parallel || whispered || standup || hearOut || workerResult) {
            // "Team task: …", or the owner's answer to a task waiting on him.
            if (rooms.roomTeam.runIfTeamTask(conversationId, conversation, host, roster, names, settings)) return true
            return rooms.roomParallel.run(conversationId, conversation, host, roster, names, settings)
        }

        val plan = RoomScheduler.plan(
            userMessage = userText,
            mode = mode,
            host = host,
            participants = participants,
            names = names,
            // open_floor rotates by who spoke LEAST recently, and the
            // transcript is the only state that knows. Newest first, deduped.
            recentSpeakers = conversation.currentMessages
                .asReversed()
                .mapNotNull { it.speakerId }
                .distinct(),
        )
        if (plan.isEmpty()) return false

        // One budget for the whole round: three speakers must not add up
        // to three full turn budgets. A wake that starts after the budget is gone ends the round
        // instead of being recorded as a pass - it did not pass, it never ran.
        val roundDeadline = turnDeadlineFrom(SystemClock.elapsedRealtime())

        val hooks = RoomRoundRunner.Hooks(
                speak = { wake ->
                    // handleMessageComplete reports a model error on the
                    // service's error flow and returns normally, so "the call failed" has to be
                    // read from a NEW error for this conversation. Without this the runner saw
                    // an unchanged transcript, called it silence, and the strip said "passed".
                    val seen = engine.errors.value.mapTo(HashSet()) { it.id }
                    val before = engine.getConversationFlow(conversationId).value.currentMessages.mapTo(HashSet()) { it.id }
                    try {
                        engine.handleMessageComplete(
                            conversationId = conversationId,
                            speakerAssistantId = wake.member,
                            roomWake = wake,
                            turnDeadlineMs = roundDeadline,
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // One member with no usable model (deleted, provider off) fails alone;
                        // it used to end the whole round and pause the queue.
                        val who = names[wake.member]?.ifBlank { null } ?: "A member"
                        engine.addError(
                            IllegalStateException("$who: ${failure.message ?: failure.javaClass.simpleName}", failure),
                            conversationId,
                        )
                    }
                    // A room taking turns spends too: its turns never reached today's spend.
                    rooms.roomParallel.recordSpend(
                        conversationId,
                        engine.getConversationFlow(conversationId).value.currentMessages
                            .filter { it.id !in before && it.role == MessageRole.ASSISTANT },
                        settings,
                    )
                    engine.errors.value.none { error ->
                        error.conversationId == conversationId && error.id !in seen &&
                            error.origin != me.rerere.rikkahub.service.ChatErrorOrigin.WARNING
                    }
                },
                transcript = { engine.getConversationFlow(conversationId).value.currentMessages },
                onPass = { wake -> recordMarker(conversationId, wake.member, failed = false) },
                // A host alone that said PASS answers again: its "PASS" never stays as a bubble.
                discard = { wake -> dropPassTail(conversationId, wake.member) },
                onFail = { wake -> recordMarker(conversationId, wake.member, failed = true) },
                isStopped = { isTurnExpired(roundDeadline, SystemClock.elapsedRealtime()) },
                nextWake = { spoken, last, transcript ->
                    // Every wake can hand a point on, not just the
                    // host's, and not just in host_invites. The guard that used to live here is
                    // now the scheduler's judgement about who may be addressed and whether the
                    // budget allows it.
                    val reply = transcript.asReversed()
                        .firstOrNull {
                            it.role == MessageRole.ASSISTANT && it.speakerId == last.member
                        }
                        ?.toText()
                        .orEmpty()
                    RoomScheduler.addressedBy(
                        speakerReply = reply,
                        mode = mode,
                        speaker = last.member,
                        host = host,
                        participants = participants,
                        names = names,
                        alreadySpoken = spoken,
                    )
                },
        )

        var outcome = runner.run(first = plan, hooks = hooks)

        // The second round, and the only place work gets finished
        // without the user saying anything. At most ONE per user message: a member that creates a
        // task while continuing must not be able to wake the room again, or a room never stops.
        val continuation = continuationWakes(
            conversationId = conversationId,
            host = host,
            outcome = outcome,
        )
        if (continuation.isNotEmpty()) {
            val second = runner.run(first = continuation, hooks = hooks)
            outcome = outcome.copy(
                wakes = outcome.wakes + second.wakes,
                spoke = outcome.spoke + second.spoke,
                passed = outcome.passed + second.passed,
                failed = outcome.failed + second.failed,
                stopped = second.stopped,
                pendingApproval = second.pendingApproval,
            )
            Log.i(TAG, "room round: continuation woke ${continuation.map { it.member }}")
        }

        Log.i(
            TAG,
            "room round: mode=${mode.wire} spoke=${outcome.spoke.size} " +
                "passed=${outcome.passed.size} failed=${outcome.failed.size} stopped=${outcome.stopped} " +
                "pendingApproval=${outcome.pendingApproval} budgetExhausted=${outcome.budgetExhausted}",
        )
        return true
    }

    /**
     * Room work started outside an owner message: "Let them continue" (left-over hand-offs) or a
     * raised hand the owner let in. Runs the same parallel round with that one starting point.
     */
    suspend fun runParallelExtra(
        conversationId: Uuid,
        pendingHops: List<me.rerere.rikkahub.room.HopRequest> = emptyList(),
        forced: me.rerere.rikkahub.room.RoomRoundEngine.MemberRun? = null,
    ): Boolean {
        val conversation = engine.getConversationFlow(conversationId).value
        if (!conversation.roomMode.isRoom) return false
        val host = conversation.roomHostId ?: conversation.assistantId
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        val names = RoomText.memberNames(settings.assistants, defaultMemberName)
        val participants = RoomScheduler.pruneMembers(host, conversation.participants, names)
        val roster = RoomScheduler.members(host, participants)
        if (roster.size < RoomScheduler.MIN_MEMBERS) return false
        return rooms.roomParallel.run(
            conversationId = conversationId,
            loaded = conversation,
            host = host,
            roster = roster,
            names = names,
            settings = settings,
            pendingHops = pendingHops,
            forced = forced,
        )
    }

    /**
     * Who gets woken by the second round.
     *
     * Returns nothing when the first round stopped (user stop, deadline, or a tool parked for
     * approval): reading the board then would wake somebody behind a dialog the user has not
     * answered. Returns nothing when the board has no live work, which is the common case - a room
     * that produced no tasks pays exactly one round, as before.
     */
    /**
     * Finished worker runs close their tasks before the round plans, so a
     * member sees the result on the board in the SAME turn the user asked something else. Reconcile
     * never dispatches and never throws: a failure here leaves the board as it was.
     */
    private suspend fun reconcileWorkers() {
        val store = roomTaskStore ?: return
        runCatching {
            val registry = org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.subagent.SubAgentRegistry>()
            val wiring = me.rerere.rikkahub.room.RoomWorkerWiring(
                store = store,
                lookupRun = { runId -> registry.get(runId) },
                dispatch = { _, _ -> error("reconcile never dispatches") },
            )
            val settled = wiring.reconcile()
            if (settled > 0) Log.i(TAG, "room board: $settled task(s) settled from worker runs")
        }.onFailure { error ->
            Log.w(TAG, "room board reconcile failed: ${error.message}", error)
        }
    }

    private suspend fun continuationWakes(
        conversationId: Uuid,
        host: Uuid,
        outcome: RoomRoundRunner.Outcome,
    ): List<RoomWake> {
        if (outcome.stopped || outcome.pendingApproval) return emptyList()
        val store = roomTaskStore ?: return emptyList()
        val tasks = runCatching { store.read(conversationId.toString()) }.onFailure { error ->
            Log.w(TAG, "room board read failed: ${error.message}", error)
        }.getOrNull() ?: return emptyList()
        val claimed = tasks
            .filter { it.status == RoomTaskEntity.Status.CLAIMED.wire && it.ownerMember != null }
            .mapNotNull { task ->
                task.ownerMember?.let { rawId -> parseMember(rawId)?.let { id -> id to task.title } }
            }
        val blocked = tasks
            .filter { it.status == RoomTaskEntity.Status.BLOCKED.wire && it.ownerMember != null }
            .mapNotNull { task ->
                task.ownerMember?.let { rawId ->
                    parseMember(rawId)?.let { id -> id to (task.blockedOn ?: task.title) }
                }
            }
        val spoken = (outcome.spoke + outcome.passed + outcome.failed).toSet()
        return RoomScheduler.planContinuation(
            claimed = claimed,
            blocked = blocked,
            host = host,
            spokenThisRound = spoken,
        )
    }

    /** A member id that no longer parses cannot be woken; [RoomScheduler.pruneMembers] drops it. */
    private fun parseMember(raw: String): Uuid? =
        runCatching { Uuid.parse(raw) }.onFailure { error ->
            Log.w(TAG, "room board row names an unparseable member: ${error.message}", error)
        }.getOrNull()

    /**
     * Records a contentless outcome for [member]: "had nothing to say" ([failed] = false) or
     * "could not answer" ([failed] = true).
     *
     * For a pass, when the member's turn is still the tail of the transcript it is REPLACED - the
     * model answered with the sentinel and left a text part behind, which must not survive as a
     * bubble. A failure produced no message at all, so it is only ever appended: rewriting the
     * tail there would delete a previous turn that did succeed.
     */
    private suspend fun recordMarker(conversationId: Uuid, member: Uuid, failed: Boolean) {
        engine.updateConversationState(conversationId) { conversation ->
            val nodes = conversation.messageNodes.toMutableList()
            val passTail = if (failed) {
                null
            } else {
                nodes.lastOrNull()?.takeIf { node ->
                    val message = node.currentMessage
                    message.role == MessageRole.ASSISTANT &&
                        message.speakerId == member &&
                        message.parts.none { it is UIMessagePart.Tool }
                }
            }
            if (passTail != null) {
                // Keep everything the turn paid for - usage, model id, timestamps, recall
                // annotations - and drop only the content. A fresh marker would erase the
                // token accounting of a turn that did, after all, cost money.
                val marker = passTail.currentMessage.copy(
                    parts = emptyList(),
                    stopReason = RoomPass.STOP_REASON,
                )
                val variants = passTail.messages.toMutableList()
                val index = passTail.selectIndex.coerceIn(0, variants.lastIndex)
                variants[index] = marker
                nodes[nodes.lastIndex] = passTail.copy(messages = variants)
            } else {
                val marker = if (failed) RoomPass.failureMarker(member) else RoomPass.marker(member)
                nodes += marker.toMessageNode()
            }
            conversation.copy(messageNodes = nodes)
        }
        engine.persistLiveState(conversationId)
    }

    /**
     * Removes [member]'s turn at the tail of the transcript (a lone host's "PASS", before it answers
     * again). Its cost was already added to today's spend when the turn ended.
     */
    private suspend fun dropPassTail(conversationId: Uuid, member: Uuid) {
        engine.updateConversationState(conversationId) { conversation ->
            val tail = conversation.messageNodes.lastOrNull()?.currentMessage
            val mine = tail != null && tail.role == MessageRole.ASSISTANT && tail.speakerId == member &&
                tail.parts.none { it is UIMessagePart.Tool }
            if (mine) conversation.copy(messageNodes = conversation.messageNodes.dropLast(1)) else conversation
        }
        engine.persistLiveState(conversationId)
    }

    /** Persists a pruned roster so the settings sheet and the transcript agree. */
    private suspend fun persistParticipants(conversationId: Uuid, participants: List<Uuid>) {
        engine.updateConversationState(conversationId) { conversation ->
            conversation.copy(participants = participants)
        }
        engine.persistLiveState(conversationId)
    }
}

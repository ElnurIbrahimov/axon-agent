package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomText

/** Same tag value as the pre-split ChatService code so logcat continuity is kept. */
private const val TAG = "ChatService"

/**
 * The glue between an owner message and a room's round. Everything decision-shaped lives in
 * `room/` and is unit-tested without Android. This class only:
 *
 *  - decides whether a conversation gets a round at all (room? headless? two members?);
 *  - builds the roster/names from settings;
 *  - closes out finished workers on the board;
 *  - hands the round to the team task or to the one in-turn engine ([ChatRoomParallel]).
 *
 * Headless senders (cron, Telegram, browser, sub-agent, workflow) are refused here rather than
 * in the scheduler: they must keep driving the host with exactly one turn, because a scheduled
 * job that fans out to six agents spends six times the tokens for an audience of nobody.
 */
internal class ChatRoomRoundController(private val engine: RoomHost, private val rooms: ChatRoomOrchestrator) {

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
     * caller knows NOT to run the ordinary single turn afterwards. Every room answers through the
     * same in-turn engine, whatever its stored mode or answer setting.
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
        // Close out finished workers before anyone speaks, or a member
        // would plan its turn against a board that still says "claimed" for work already done.
        reconcileWorkers()

        // "Team task: …", or the owner's answer to a task waiting on him.
        if (rooms.roomTeam.runIfTeamTask(conversationId, conversation, host, roster, names, settings)) return true
        return rooms.roomParallel.run(conversationId, conversation, host, roster, names, settings)
    }

    /**
     * Room work started outside an owner message: "Let them continue" (left-over hand-offs), a
     * sum-up, or a member he let in. Runs the same round with that one starting point.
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

    /** Persists a pruned roster so the settings sheet and the transcript agree. */
    private suspend fun persistParticipants(conversationId: Uuid, participants: List<Uuid>) {
        engine.updateConversationState(conversationId) { conversation ->
            conversation.copy(participants = participants)
        }
        engine.persistLiveState(conversationId)
    }
}

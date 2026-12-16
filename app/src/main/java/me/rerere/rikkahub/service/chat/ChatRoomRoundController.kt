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
 *  - hands the round to the team task or to the one in-turn engine ([ChatRoomParallel]);
 *  - B7 §2.3: runs a crew task in a one-to-one chat with a lead that has seats.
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
        // Not a room: a crew task in a one-to-one chat, or nothing (the ordinary single turn).
        if (!mode.isRoom) return runOneToOneCrewTask(conversationId, conversation, host, names, settings)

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
     * B7 §2.3: "Crew task: …" in a one-to-one chat whose assistant has working seats, or his next
     * message while that task is active. The chat stays a 1:1 (no participants, no room mode); the
     * task runs with the lead and its seats' crew members as a roster only the task sees: read items
     * as the seats' helpers, every visible turn the lead's. False: an ordinary turn answers.
     */
    private suspend fun runOneToOneCrewTask(
        conversationId: Uuid,
        conversation: Conversation,
        lead: Uuid,
        names: Map<Uuid, String>,
        settings: me.rerere.rikkahub.data.datastore.Settings,
    ): Boolean {
        // His own chat in the app only: a scheduled, bridged or sub-agent sender keeps its one turn.
        if (HeadlessConversations.isHeadless(conversationId)) return false
        val leadAssistant = settings.assistants.firstOrNull { it.id == lead } ?: return false
        val roster = me.rerere.rikkahub.subagent.CrewSeats.roster(leadAssistant, settings.assistants)
        val active = conversation.roomConfig.teamTask?.active == true
        if (roster.size < RoomScheduler.MIN_MEMBERS) {
            // His seats are all off or gone: a task still open could never go on. It ends, and the
            // chat says so; that line is the answer to this message (B7 fix round).
            return active && rooms.roomTeam.endForNoCrew(conversationId, leadAssistant.name)
        }
        val text = me.rerere.rikkahub.room.RoomAside.lastUser(conversation.currentMessages)?.toText().orEmpty()
        if (!active && me.rerere.rikkahub.room.RoomTaskFlow.goalOf(text) == null) return false
        reconcileWorkers()
        return rooms.roomTeam.runIfTeamTask(conversationId, conversation, lead, roster, names, settings)
    }

    /**
     * B7: [message] would start a crew task in this one-to-one chat: his own chat, "Crew task: …",
     * a lead with working seats. Regenerating it runs the task again (ChatService.regenerateAtMessage).
     */
    suspend fun startsOneToOneCrewTask(conversationId: Uuid, conversation: Conversation, message: me.rerere.ai.ui.UIMessage): Boolean {
        if (conversation.roomMode.isRoom || HeadlessConversations.isHeadless(conversationId)) return false
        if (me.rerere.rikkahub.room.RoomTaskFlow.goalOf(message.toText()) == null) return false
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        val lead = settings.assistants.firstOrNull { it.id == (conversation.roomHostId ?: conversation.assistantId) } ?: return false
        return me.rerere.rikkahub.subagent.CrewSeats.roster(lead, settings.assistants).size >= RoomScheduler.MIN_MEMBERS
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
            val settled = me.rerere.rikkahub.room.RoomDelegation(store).reconcile { runId ->
                me.rerere.rikkahub.room.RoomDelegation.outcomeOf(registry.get(runId))
            }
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

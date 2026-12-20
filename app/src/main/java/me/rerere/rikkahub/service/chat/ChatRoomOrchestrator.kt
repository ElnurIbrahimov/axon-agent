package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.usage.HelperCost
import me.rerere.rikkahub.data.usage.HelperSpend
import me.rerere.rikkahub.data.usage.HelperSpendSink
import me.rerere.rikkahub.room.RoomHelperSpend
import me.rerere.rikkahub.room.RoomSumUp
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ROOM_MINUTES_QUIET_MS
import me.rerere.rikkahub.service.resolveMemoryEnabled
import me.rerere.rikkahub.subagent.SubAgentSpend
import java.time.LocalDate
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

/**
 * The room half of [ChatService] (Phase S.2): the round controllers, member presence and notes,
 * the wave preparation, the end of a round and the owner's room actions. Moved out of the engine
 * as it was; each body runs against the service it belongs to ([with]), and ChatService keeps
 * one-line pass-throughs under the old names.
 */
internal class ChatRoomOrchestrator(private val service: ChatService) {

    private val helperSpendSaves: MutableSet<Uuid> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    init {
        // Helper calls tagged with a room count in that room's spend today (addHelperSpend).
        HelperSpend.sink = HelperSpendSink { id, _, cost -> parseConversationId(id)?.let { addHelperSpend(it, cost) } }
        // So do the helpers (sub-agent runs) a room starts, and a room past its limit starts none.
        SubAgentSpend.sink = object : SubAgentSpend.Sink {
            override suspend fun book(parentChatId: String, childMessages: List<UIMessage>) {
                parseConversationId(parentChatId)?.let { bookHelperRun(it, childMessages) }
            }

            override suspend fun refusal(parentChatId: String, inFlight: me.rerere.rikkahub.room.RoomSpend): String? =
                parseConversationId(parentChatId)?.let { crewBudgetRefusal(it, inFlight) }
        }
    }

    /**
     * A helper run the room started ([conversationId] dispatched it) into the room's spend today,
     * as its turns would have counted had a member taken them. A room that is not open is read in
     * first; a chat that is not a room, or is gone, gets nothing.
     */
    internal suspend fun bookHelperRun(conversationId: Uuid, messages: List<UIMessage>) {
        if (messages.none { it.usage != null }) return
        with(service) {
            // Read first without opening anything, nor its messages: most helpers come from one-to-one chats.
            val open = sessions[conversationId]?.takeIf { it.loaded.value }?.state?.value
                ?: conversationRepo.getConversationShell(conversationId)
                ?: return
            if (!open.roomMode.isRoom) return
            val held = addConversationReference(conversationId)
            try {
                if (!held.loaded.value) initializeConversation(conversationId)
                if (!held.state.value.roomMode.isRoom) return
                roomParallel.recordSpend(conversationId, messages, me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow))
                // Only the spend changed, not a message: saved without rebuilding the chat's search
                // index, which every helper's end used to redo for the whole room.
                streamingPersistence.mark(conversationId)
                streamingPersistence.persistNow(conversationId, updateSearchIndex = false)
            } finally {
                releaseConversationReference(held)
            }
        }
    }

    /**
     * Why the room may start no more helpers today (its daily limit is used up, counting [inFlight],
     * its helpers still working), or null. A room that is not open is read without its messages:
     * this runs on every dispatch, and only the room's config is needed.
     */
    internal suspend fun crewBudgetRefusal(conversationId: Uuid, inFlight: me.rerere.rikkahub.room.RoomSpend = me.rerere.rikkahub.room.RoomSpend()): String? {
        val conversation = service.sessions[conversationId]?.takeIf { it.loaded.value }?.state?.value
            ?: service.conversationRepo.getConversationShell(conversationId)
            ?: return null
        if (!conversation.roomMode.isRoom) return null
        // He said "Carry on anyway" to the task running now: its members' helpers may spend too.
        if (roomTeam.budgetWaived(conversationId)) return null
        val config = conversation.roomConfig
        if (!config.overBudget(LocalDate.now().toString(), inFlight)) return null
        val cap = config.capUsd?.let { "$" + String.format(java.util.Locale.US, "%.2f", it) } ?: "its limit"
        return "today's budget for this crew chat ($cap) is used up, so no more helpers start from it today. " +
            "Finish with what you have; the owner can lift the limit in the chat's settings."
    }

    /**
     * A helper call booked against [conversationId] (the pick, a relevance check, the standing, the
     * split check, the minutes, the title, extraction, compaction) added to the room's spend today,
     * so the daily cap and "spent today" count them. Only a loaded room is touched: a room that is
     * not loaded keeps the call in the background ledger alone. A round saves its spend when it
     * ends; calls made while the room is idle are saved once, a moment later.
     */
    internal fun addHelperSpend(conversationId: Uuid, cost: HelperCost) {
        with(service) {
            val session = sessions[conversationId] ?: return
            if (!session.loaded.value || !session.state.value.roomMode.isRoom) return
            val day = LocalDate.now().toString()
            updateConversationState(conversationId) { RoomHelperSpend.apply(it, day, cost) }
            if (session.getJob() != null || !helperSpendSaves.add(conversationId)) return
            // Let go of this session only: a delete meanwhile may have put a newer one in its place.
            val held = addConversationReference(conversationId)
            appScope.launch(Dispatchers.IO) {
                try {
                    kotlinx.coroutines.delay(HELPER_SPEND_SAVE_DELAY_MS)
                    helperSpendSaves.remove(conversationId)
                    persistLiveState(conversationId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "room helper spend save failed", e)
                } finally {
                    helperSpendSaves.remove(conversationId)
                    releaseConversationReference(held)
                }
            }
        }
    }

    /**
     * audit/rooms P3 - a room round is a sequence of ordinary turns behind a scheduler. The
     * controller holds the glue; every decision it makes is a pure function in `room/`.
     */
    val roomRound: ChatRoomRoundController by lazy { ChatRoomRoundController(service.roomHost, this) }

    // ---- Rooms: everyone answers at once ----

    val roomParallel: ChatRoomParallel by lazy {
        ChatRoomParallel(service.roomHost, this)
    }

    /** Rooms: "do they disagree?" after a round that asked for a choice. */
    val roomSplit: ChatRoomSplit by lazy {
        ChatRoomSplit(service.roomHost)
    }

    fun launchRoomSplitCheck(conversationId: Uuid, block: suspend () -> Unit) {
        with(service) { launchAuxJob(conversationId, AuxJobKind.ROOM_SPLIT, block) }
    }

    private val roomMinutes by lazy { ChatRoomMinutes(service.roomHost) }

    /** Where the room stands after a round with several speakers. */
    val roomStanding: ChatRoomStanding by lazy { ChatRoomStanding(service.roomHost) }

    /** What changed a member's mind (C2), asked once when its sheet opens. */
    val roomMindChange: ChatRoomMindChange by lazy { ChatRoomMindChange(service.roomHost) }

    /** Closing an aside (C3): its one line back to the room. */
    val roomAside: ChatRoomAside by lazy { ChatRoomAside(service) }

    fun launchRoomStanding(conversationId: Uuid, block: suspend () -> Unit) {
        with(service) { launchAuxJob(conversationId, AuxJobKind.ROOM_STANDING, block) }
    }

    /**
     * Nothing running, queued or waiting on an approval in this chat. A message kept from before
     * the app closed does not count: it waits for his Resume, so the room would never be calm.
     */
    fun roomIsCalm(conversationId: Uuid): Boolean {
        with(service) {
            val session = getOrCreateSession(conversationId)
            if (session.getJob() != null) return false
            if (session.messageQueue.state.value.messages.any { !it.restored }) return false
            return session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }
        }
    }

    /**
     * Today's minutes for the room, written once it has been quiet a moment (a newer round replaces
     * this). An aside writes none: what it came to goes back to its room as one line. A chat room
     * keeps no minutes: it is a hangout, not a meeting.
     */
    fun launchRoomMinutes(conversationId: Uuid) {
        with(service) {
            val config = getConversationFlow(conversationId).value.roomConfig
            if (!me.rerere.rikkahub.room.RoomAside.writesMinutes(config)) return
            launchAuxJob(conversationId, AuxJobKind.ROOM_MINUTES) {
                if (config.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL) return@launchAuxJob
                kotlinx.coroutines.delay(ROOM_MINUTES_QUIET_MS)
                roomMinutes.write(conversationId)
            }
        }
    }

    private val roomNudges = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()

    /**
     * The owner's note for a working member; it reads it at its next step. False when the member
     * is no longer working (the note would land on an unrelated later turn).
     */
    fun nudgeRoomMember(conversationId: Uuid, member: Uuid, text: String): Boolean {
        val note = text.trim().take(500).ifEmpty { return false }
        // At work or about to start (notes still unread when the round ends are dropped with it).
        val presence = roomPresenceFlow(conversationId).value.members[member]
        val working = presence != null && (presence.live || presence.state == me.rerere.rikkahub.room.MemberState.QUEUED)
        if (!working) return false
        roomNudges.getOrPut("$conversationId/$member") { java.util.Collections.synchronizedList(mutableListOf()) }.add(note)
        return true
    }

    /** Every member's notes end with the round. */
    fun clearAllRoomNudges(conversationId: Uuid) {
        roomNudges.keys.removeAll { it.startsWith("$conversationId/") }
    }

    fun roomNudgesFor(conversationId: Uuid, member: Uuid): List<String> =
        roomNudges["$conversationId/$member"]?.toList().orEmpty()

    fun clearRoomNudges(conversationId: Uuid, member: Uuid) {
        roomNudges.remove("$conversationId/$member")
    }

    /** Rooms: team tasks (a lead, a plan, workers, a checked answer). */
    val roomTeam: ChatRoomTeamTask by lazy {
        ChatRoomTeamTask(service.roomHost, this)
    }

    /** Ends the room's team task: a running one stops with the generation. */
    suspend fun endTeamTask(conversationId: Uuid) {
        with(service) {
            if (getOrCreateSession(conversationId).getJob() != null) stopGeneration(conversationId)
        }
        roomTeam.cancel(conversationId)
    }

    internal val roomPresences =
        java.util.concurrent.ConcurrentHashMap<Uuid, MutableStateFlow<me.rerere.rikkahub.room.RoomPresence>>()

    /**
     * The chat's session ended: its presence goes too, unless a screen still watches it (a new
     * one is made on the next read). It was kept for every room ever opened.
     */
    fun forgetRoomPresence(conversationId: Uuid) {
        roomPresences.computeIfPresent(conversationId) { _, presence -> presence.takeIf { it.subscriptionCount.value > 0 } }
    }

    /** System animations are off: a reply then appears whole, so nothing waits for it to type in. */
    fun reducedMotion(): Boolean = me.rerere.rikkahub.ui.hooks.isReducedMotion(service.context.contentResolver)

    /** What each member of a room is doing right now (roster strip, live line, spinners, orb). */
    fun roomPresenceFlow(conversationId: Uuid): StateFlow<me.rerere.rikkahub.room.RoomPresence> =
        roomPresences.getOrPut(conversationId) { MutableStateFlow(me.rerere.rikkahub.room.RoomPresence.EMPTY) }

    fun updateRoomPresence(
        conversationId: Uuid,
        update: (me.rerere.rikkahub.room.RoomPresence) -> me.rerere.rikkahub.room.RoomPresence,
    ) {
        roomPresences.getOrPut(conversationId) { MutableStateFlow(me.rerere.rikkahub.room.RoomPresence.EMPTY) }
            .update(update)
    }

    /** Before a wave: once, while nobody is writing (members never do these themselves). */
    suspend fun roomPrepareWave(conversationId: Uuid, hostId: Uuid) {
        with(service) {
            updateConversationState(conversationId) { it.copy(chatSuggestions = emptyList()) }
            approval.checkInvalidMessages(conversationId)
        }
        // One compaction for the room, with the host's model, instead of one per member.
        runCatching { roomCompactOnce(conversationId, hostId) }
            .onFailure { Log.w(TAG, "room compaction before the wave failed", it) }
    }

    private suspend fun roomCompactOnce(conversationId: Uuid, hostId: Uuid) {
        with(service) {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
            if (!settings.enableAutoCompaction) return
            val conversation = getConversationFlow(conversationId).value
            val assistant = settings.getAssistantById(hostId) ?: return
            val modelId = conversation.roomConfig.modelOf(hostId) ?: assistant.chatModelId ?: settings.chatModelId
            val model = modelId?.let { settings.findModelById(it) } ?: return
            compactionController.prepareMessagesForGeneration(
                conversation = conversation,
                settings = settings,
                assistant = assistant,
                model = model,
                processingStatus = getOrCreateSession(conversationId).processingStatus,
                // Without it this was a no-op: members never compact mid-wave, so the room grew
                // until every member hit the window. A waiting approval blocks it (see the check).
                atTurnStart = true,
            )
        }
    }

    /**
     * A member's request was too long for its model and nobody else is writing any more: one
     * forced compaction with that member's model, as a 1:1 chat does before its context-limit
     * retry. False when it could not compact (then the member's failure stands).
     */
    suspend fun roomCompactForOverflow(conversationId: Uuid, memberId: Uuid): Boolean {
        with(service) {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
            if (!settings.enableAutoCompaction) return false
            val conversation = getConversationFlow(conversationId).value
            val assistant = settings.getAssistantById(memberId) ?: return false
            val modelId = conversation.roomConfig.modelOf(memberId) ?: assistant.chatModelId ?: settings.chatModelId
            val model = modelId?.let { settings.findModelById(it) } ?: return false
            return try {
                compactionController.prepareMessagesForGeneration(
                    conversation = conversation,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = getOrCreateSession(conversationId).processingStatus,
                    force = true,
                    compactEntireContext = true,
                ).compaction != null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "room overflow compaction failed", e)
                false
            }
        }
    }

    /** Which provider a member calls ("local:" for one on this phone or the home network). */
    fun roomProviderKey(
        member: Uuid,
        conversation: Conversation,
        settings: me.rerere.rikkahub.data.datastore.Settings,
    ): String? {
        val assistant = settings.getAssistantById(member) ?: return null
        val modelId = conversation.roomConfig.modelOf(member) ?: assistant.chatModelId ?: settings.chatModelId ?: return null
        val provider = settings.findModelById(modelId)?.findProvider(settings.providers) ?: return null
        val address = (provider as? me.rerere.ai.provider.ProviderSetting.OpenAI)?.baseUrl.orEmpty()
        val local = provider.javaClass.simpleName.contains("Local", ignoreCase = true) ||
            listOf("localhost", "127.0.0.1", "192.168.", "10.0.", "10.10.").any { address.contains(it) }
        return (if (local) "local:" else "") + provider.id
    }

    /** The price of one message, or null when its model has none. */
    fun roomPriceOf(message: UIMessage, settings: me.rerere.rikkahub.data.datastore.Settings): Double? =
        me.rerere.rikkahub.data.ai.cost.conversationCost(listOf(message)) { id -> id?.let { settings.findModelById(it) } }?.usd

    /** After a round: save, then title, memory, the notification and the unread dot, once. */
    suspend fun roomRoundFinished(
        conversationId: Uuid,
        hostId: Uuid,
        speakers: List<Uuid>,
        names: Map<Uuid, String>,
        /** A whisper round: nothing of it goes into anyone's memory. */
        private: Boolean = false,
    ) {
        with(service) {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(settingsStore.settingsFlow)
            val live = getConversationFlow(conversationId).value
            // The round is over but its job still runs: saved as finished, without the stream
            // save's "interrupted" mark on the last reply.
            runCatching { saveSettledState(conversationId) }
                .onFailure { Log.w(TAG, "room round save failed", it) }
            notifications.cancelLiveUpdateNotification(conversationId)
            val waits = live.currentMessages.any { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }
            if (!waits) me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.endTurn(conversationId)
            if (speakers.isEmpty() && !waits) return
            val headless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)
            // A room bridged to someone else: their lines would be stored as his (any user message
            // with no app origin reads as the owner's), so the round feeds no memories, commitments
            // or continuity.
            val othersTurn = me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId)
            val host = settings.getAssistantById(hostId) ?: settings.getCurrentAssistant()
            // A whisper round feeds nothing: no title from its text, and no memories or commitments
            // (commitments used to be extracted from the private exchange).
            if (!private) {
                launchAuxJob(conversationId, AuxJobKind.TITLE) {
                    aux.generateTitle(conversationId, getConversationFlow(conversationId).value)
                }
                // His facts from the round go to the shared pool every member with memory on reads
                // (not only the host's own), and only his own lines are a source: each speaker is
                // labelled, so one agent's guess about him is never stored as what he said.
                val extractor = roomMemoryExtractor(
                    host = host,
                    members = live.participants.mapNotNull { settings.getAssistantById(it) },
                    roomMemory = live.memoryEnabled,
                )
                val view = RoomExtractionView(
                    hostId = hostId,
                    names = settings.assistants.associate { it.id to it.name } + names,
                    ownerName = ownerName(settings),
                )
                if (!othersTurn) {
                    launchAuxJob(conversationId, AuxJobKind.EXTRACTION) {
                        aux.extractAfterTurn(conversationId, extractor, headlessAtSchedule = headless, room = view)
                    }
                }
            }
            // A whisper round stays out of companionship continuity too.
            if (!headless && !private && !othersTurn) {
                launchAuxJob(conversationId, AuxJobKind.COMPANION) {
                    speakers.forEach { member ->
                        runCatching { companionPreferences.recordTurn(member.toString(), conversationId.toString()) }
                            .onFailure { Log.w(TAG, "companion recordTurn failed", it) }
                    }
                }
            }
            val senderName = speakers.mapNotNull { names[it]?.ifBlank { null } }.joinToString(", ")
                .ifBlank { host.name }
            if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
                val pendingTool = live.currentMessages.asReversed().asSequence()
                    .flatMap { it.parts.asReversed().asSequence() }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .firstOrNull { it.isPending }
                if (pendingTool != null) {
                    notifications.sendToolApprovalRequiredNotification(
                        conversationId = conversationId,
                        senderName = senderName,
                        pendingTool = pendingTool,
                    )
                } else {
                    notifications.sendGenerationDoneNotification(conversationId, senderName)
                }
            }
            if (!waits && !live.isEphemeral && !headless) {
                val read = isForeground.value && conversationId in conversationsOnScreen
                appScope.launch(Dispatchers.IO) {
                    runCatching { conversationRepo.markReplyDone(conversationId, read) }
                        .onFailure { Log.w(TAG, "unread mark failed", it) }
                }
            }
        }
    }

    /** Rooms closing parked approvals for the owner's queued message (one repair at a time). */
    val roomRepairing: MutableSet<Uuid> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** "Let them continue": the hand-offs the round stopped at, with three more allowed. */
    /** False while the room is still busy (the tap does nothing yet, and the screen says so). */
    fun continueRoomHops(conversationId: Uuid): Boolean {
        if (service.getOrCreateSession(conversationId).getJob() != null) return false
        val hops = roomParallel.takeLeftOver(conversationId)
        if (hops.isEmpty()) return true
        updateRoomPresence(conversationId) { it.copy(continueOffer = false) }
        launchRoomJob(conversationId) { roomRound.runParallelExtra(conversationId, pendingHops = hops) }
        return true
    }

    /** "Stop here": the left-over hand-offs are dropped. */
    fun dismissRoomHops(conversationId: Uuid) = roomParallel.dismissLeftOver(conversationId)

    /**
     * His answer to "Part of the task, or just chat?" for a message held during a team task.
     * False while the room is still busy (the tap does nothing yet).
     */
    fun answerRoomChatOrTask(conversationId: Uuid, partOfTask: Boolean): Boolean {
        if (service.getOrCreateSession(conversationId).getJob() != null) return false
        launchRoomJob(conversationId) { roomTeam.answerChatOrTask(conversationId, partOfTask) }
        return true
    }

    /** "Everyone, just this once": the next round ignores today's room budget. */
    fun allowRoomOnce(conversationId: Uuid) = roomParallel.allowOnce(conversationId)

    /**
     * "Sum up": the host writes a short synthesis of the last round where two or more members
     * spoke, as its own message. It runs as a PANEL_SYNTHESIS turn (it reads every answer and may
     * name colleagues), told to keep to three lines through a note on its turn, and its usage
     * counts in the room's spend like any turn. Nothing happens while the room is busy, when no
     * such round is the newest, or when that round is already summed up.
     */
    suspend fun sumUp(conversationId: Uuid) {
        val conversation = service.getConversationFlow(conversationId).value
        if (!conversation.roomMode.isRoom) return
        if (service.getOrCreateSession(conversationId).getJob() != null) return
        val host = conversation.roomHostId ?: conversation.assistantId
        if (RoomSumUp.anchorOf(conversation.currentMessages, host) == null) return
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(service.settingsStore.settingsFlow)
        roomNudges.getOrPut("$conversationId/$host") { java.util.Collections.synchronizedList(mutableListOf()) }
            .add(RoomSumUp.note(ownerName(settings)))
        val launched = launchRoomJob(conversationId) {
            try {
                roomRound.runParallelExtra(
                    conversationId,
                    forced = me.rerere.rikkahub.room.RoomRoundEngine.MemberRun(
                        wake = me.rerere.rikkahub.room.RoomWake(host, isLast = false, reason = me.rerere.rikkahub.room.WakeReason.PANEL_SYNTHESIS),
                    ),
                )
            } finally {
                clearRoomNudges(conversationId, host)
            }
        }
        // Busy after all: the note must not reach the host's next ordinary turn.
        if (!launched) clearRoomNudges(conversationId, host)
    }

    /**
     * Runs extra room work as the conversation's generation job (Stop and the queue respect it).
     * False when the room was already busy (nothing was started).
     */
    private fun launchRoomJob(conversationId: Uuid, block: suspend () -> Unit): Boolean {
        with(service) {
            val session = getOrCreateSession(conversationId)
            synchronized(session) {
                if (session.getJob() != null) return false
                val job = launchGenerationJob(conversationId) {
                    try {
                        val replyBefore = replyMark(conversationId)
                        block()
                        _generationDoneFlow.emit(me.rerere.rikkahub.service.TurnDone(conversationId, replyBefore, startedInApp = true))
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        addError(e, conversationId, title = context.getString(R.string.error_title_generation), origin = ChatErrorOrigin.REPLY)
                    }
                }
                beginMainGeneration(conversationId)
                session.setJob(job)
            }
        }
        return true
    }

    // Rooms: the board a member's cue shows. Resolved lazily (Koin), like the round controller.
    val roomClaimStore: me.rerere.rikkahub.room.RoomClaimStore by lazy {
        org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.room.RoomClaimStore>()
    }

    val roomTaskStore: RoomTaskStore by lazy {
        org.koin.core.context.GlobalContext.get().get<RoomTaskStore>()
    }

    /** The name his profiles give, read at most once per [OWNER_NAME_TTL_MS] (every turn and pick asks). */
    @Volatile private var profileName: Pair<Long, String>? = null

    /**
     * His name for the rooms ([me.rerere.rikkahub.room.RoomOwnerName]): his nickname when set,
     * else the name his assistants' "About the user" profile uses (the shared one first, then each
     * assistant's own); "" when neither has one.
     */
    suspend fun ownerName(settings: me.rerere.rikkahub.data.datastore.Settings): String {
        val nickname = settings.displaySetting.userNickname.trim()
        if (nickname.isNotEmpty()) return me.rerere.rikkahub.room.RoomOwnerName.resolve(nickname, emptyList())
        val now = System.currentTimeMillis()
        profileName?.takeIf { now - it.first < OWNER_NAME_TTL_MS }?.let { return it.second }
        val scopes = listOf(me.rerere.rikkahub.data.repository.MemoryRepository.GLOBAL_MEMORY_ID) +
            settings.assistants.filter { !it.useGlobalMemory }.map { it.id.toString() }
        var name = ""
        try {
            for (scope in scopes.take(PROFILES_READ)) {
                name = me.rerere.rikkahub.room.RoomOwnerName.resolve("", listOf(service.memoryRepository.getUserProfile(scope)?.content))
                if (name.isNotEmpty()) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "room owner name: profiles unavailable", e)
        }
        profileName = now to name
        return name
    }
}

/** How long a profile's name is reused before the profiles are read again. */
private const val OWNER_NAME_TTL_MS = 10 * 60_000L

/** Profiles read at most, looking for his name. */
private const val PROFILES_READ = 6

/** How long helper calls made while a room is idle wait before their spend is saved (one save for a burst). */
private const val HELPER_SPEND_SAVE_DELAY_MS = 2_000L

private fun parseConversationId(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (notAnId: IllegalArgumentException) {
    null
}

/**
 * Who writes a room round's facts about the owner: the host, on the shared pool (every member with
 * memory on also reads a few shared rows each turn, so all of them learn from the room, not only the
 * host), with memory on when any member has it on. The room's own memory switch applies to each.
 */
internal fun roomMemoryExtractor(host: Assistant, members: List<Assistant>, roomMemory: Boolean?): Assistant =
    host.copy(
        enableMemory = (listOf(host) + members).any { resolveMemoryEnabled(roomMemory, it.enableMemory) },
        useGlobalMemory = true,
    )

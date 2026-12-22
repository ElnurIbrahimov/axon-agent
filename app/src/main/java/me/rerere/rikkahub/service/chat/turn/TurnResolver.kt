package me.rerere.rikkahub.service.chat.turn

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomTaskBoard
import me.rerere.rikkahub.room.RoomTurnInputs
import me.rerere.rikkahub.service.TurnAttempt
import me.rerere.rikkahub.service.buildFailoverChain
import me.rerere.rikkahub.service.modelForRun
import me.rerere.rikkahub.service.resolveMemoryEnabled

private const val TAG = "ChatService"

/**
 * Works out a turn's fixed facts: who answers, in which room, on which model. It runs outside the
 * stream's error handling: a missing model or a disabled provider throws to the turn's caller.
 */
internal class TurnResolver(private val host: TurnHost) {

    suspend fun resolve(conversationId: Uuid, attempt: TurnAttempt): TurnContext {
        val turnDeadlineMs = attempt.turnDeadlineMs
        val turnClock = attempt.turnClock
        val speakerAssistantId = attempt.speakerAssistantId
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
        // One deadline for the whole user turn. The first attempt
        // computes it; every re-entry below passes it back in, so a context-limit retry, a
        // failover and a reflection retry all spend from the same budget instead of each
        // getting a fresh one.
        val turnDeadline = turnDeadlineMs
            ?: me.rerere.rikkahub.data.ai.turnDeadlineFrom(android.os.SystemClock.elapsedRealtime())
        // A recording moves the deadline later; every re-entry below shares this clock so a retry
        // keeps what a recording gave back.
        val clock = turnClock ?: me.rerere.rikkahub.data.ai.TurnClock(turnDeadline)
        // Resolve the assistant from this conversation's own assistantId — the global
        // current-assistant pointer can have moved if the user switched assistants while
        // this generation was queued (multi-assistant crosstalk). Everything downstream
        // (model, memories, tools, sender name) keys off this resolved assistant.
        val initialConversation = host.getConversationFlow(conversationId).value
        val resolvedAssistant = settings.getAssistantById(speakerAssistantId ?: initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        // Someone other than the owner started this turn: only his safe list (McpUrlGuard.isOthersTurn),
        // and none of his memories or his list of chats in the prompt.
        val othersTurn = me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId)
        val assistant = resolveAssistant(conversationId, speakerAssistantId, initialConversation, resolvedAssistant, othersTurn)
        val roomFacts = resolveRoom(conversationId, attempt, settings, initialConversation, othersTurn)
        val isRoomMember = roomFacts.room?.roomSelfId != null
        val picked = resolveModel(conversationId, attempt, settings, initialConversation, assistant, othersTurn, isRoomMember)
        val model = picked.model

        val senderName = if (assistant.useAssistantAvatar || isRoomMember) {
            assistant.name.ifEmpty { host.context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)
        return TurnContext(
            conversationId = conversationId,
            attempt = attempt,
            settings = settings,
            turnDeadline = turnDeadline,
            clock = clock,
            initialConversation = initialConversation,
            assistant = assistant,
            othersTurn = othersTurn,
            sealedForWake = roomFacts.sealedForWake,
            roomTurnStartIds = roomFacts.roomTurnStartIds,
            room = roomFacts.room,
            effectiveFailoverChain = picked.effectiveFailoverChain,
            model = model,
            senderName = senderName,
            useExternalWebSearch = useExternalWebSearch,
        )
    }

    // SOTA round - per-conversation memory override ("Memory for this chat" in the drawer):
    // null inherits the assistant flag; true/false pins recall for this run only. The copy
    // drives the memory fetch below, the memory tools, and the prompt section, so the
    // whole run is consistently gated.
    // Batch 4 Team: a working sub-agent child runs with its agent's persona (stored on the
    // child chat) and its memory choice (also stored there), whatever the assistant allows.
    // A scheduled run may cap its thinking for this run only (the Daily brief, see
    // cronReasoningCap); the assistant's own level for every other chat is untouched.
    // A room member thinks at the room's level when one is set ("+" sheet, Thinking).
    private fun resolveAssistant(
        conversationId: Uuid,
        speakerAssistantId: Uuid?,
        initialConversation: Conversation,
        resolvedAssistant: Assistant,
        othersTurn: Boolean,
    ): Assistant = me.rerere.rikkahub.subagent.SubAgentOverlay.forChildRun(
        resolvedAssistant.copy(
            enableMemory = !othersTurn && resolveMemoryEnabled(
                overridden = initialConversation.memoryEnabled,
                assistantEnabled = resolvedAssistant.enableMemory,
            ),
            enableRecentChatsReference = resolvedAssistant.enableRecentChatsReference && !othersTurn,
            reasoningLevel = me.rerere.rikkahub.data.ai.tools.cappedReasoningLevel(
                me.rerere.rikkahub.room.RoomModels.reasoningFor(
                    initialConversation,
                    speakerAssistantId,
                    resolvedAssistant.reasoningLevel,
                ),
                me.rerere.rikkahub.data.ai.tools.HeadlessConversations.reasoningCap(conversationId),
            ),
        ),
        isChild = me.rerere.rikkahub.subagent.SubAgentChildren.isChild(conversationId),
    )

    /** The room's facts, and the ids a crew task in a one-to-one chat needs as well. */
    private class RoomFacts(val room: TurnRoom?, val sealedForWake: Set<Uuid>?, val roomTurnStartIds: Set<Uuid>)

    private suspend fun resolveRoom(
        conversationId: Uuid,
        attempt: TurnAttempt,
        settings: Settings,
        initialConversation: Conversation,
        othersTurn: Boolean,
    ): RoomFacts {
        val speakerAssistantId = attempt.speakerAssistantId
        // The stable group preamble is derived from the conversation itself; only the per-wake
        // cue reads the wake, so a regenerate of a peer's turn reads the instructions it had.
        val roomWake = attempt.roomWake
        val roomSealedIds = attempt.roomSealedIds
        val roomTurn = attempt.roomTurn
        // audit/rooms P3 - the speaking member of a room gets the group rules in its STABLE
        // system prompt (composition, peer provenance, the silence sentinel) and the per-wake
        // cue as a trailing synthetic user turn. Splitting them keeps the cacheable prefix
        // identical between wakes of the same speaker.
        val roomHostId = initialConversation.roomHostId ?: initialConversation.assistantId
        val roomMembers = if (initialConversation.roomMode.isRoom) {
            RoomScheduler.members(roomHostId, initialConversation.participants)
        } else {
            emptyList()
        }
        val roomNames = if (roomMembers.size > 1) {
            settings.assistants.associate { it.id to it.name }
        } else {
            emptyMap()
        }
        // Rooms: what this wake must not write into, fixed at its first attempt.
        val sealedForWake: Set<Uuid>? = if (roomWake != null) {
            roomSealedIds ?: initialConversation.currentMessages.mapTo(HashSet()) { it.id }
        } else {
            null
        }
        // Messages present when this member's turn began: only newer ones get its speaker tag
        // (an old untagged reply is the host's and must not be re-attributed).
        val roomTurnStartIds: Set<Uuid> = sealedForWake
            ?: if (speakerAssistantId != null) initialConversation.currentMessages.mapTo(HashSet()) { it.id } else emptySet()
        val roomSelfId = speakerAssistantId?.takeIf { roomMembers.size > 1 }
        // Read on a resume too (no wake, no cue): a live board also brings the board rules into
        // the stable system prompt, which must not change when an approved turn carries on.
        val roomBoard = if (roomSelfId != null) {
            runCatching { host.rooms.roomTaskStore.read(conversationId.toString()) }
                .onFailure { Log.w(TAG, "room board unavailable for the cue", it) }
                .getOrDefault(emptyList())
                .let { tasks ->
                    RoomTaskBoard.renderForCue(
                        tasks = tasks,
                        ownerNames = roomNames.entries.associate { (id, name) -> id.toString() to name },
                    )
                }
        } else {
            ""
        }
        // C3 - the room's claims list rides the cue next to the board; only open claims (stated
        // or disputed) keep the board rules in the shared rules.
        val roomClaimRows = if (roomSelfId != null) {
            runCatching { host.rooms.roomClaimStore.read(conversationId.toString()) }
                .onFailure { Log.w(TAG, "room claims unavailable for the cue", it) }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val roomClaims = me.rerere.rikkahub.room.RoomClaims.renderForCue(
            roomClaimRows,
            roomNames.entries.associate { (id, name) -> id.toString() to name },
        )
        // N3 - chat or work, read from the room (his pick, else its purpose or a running team task).
        // A chat room carries the board and claims only while a team task runs.
        val roomConfigNow = initialConversation.roomConfig
        val roomSocial = roomConfigNow.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
        val roomCarriesWork = roomConfigNow.carriesWork()
        val roomOwner = if (roomSelfId != null) host.rooms.ownerName(settings) else settings.displaySetting.userNickname
        // Only a room turn carries this; a 1:1 turn passes null so its request is unchanged.
        // The projection travels as a specification, not as a list, so the wire build can
        // re-apply it to the growing history without ever touching storage.
        val roomInputs = RoomTurnInputs(
            conversationId = conversationId,
            speaker = roomSelfId,
            wake = roomWake,
            hostId = roomHostId,
            members = roomMembers,
            names = roomNames,
            roles = settings.assistants.associate { it.id to it.roomRole },
            ownerName = roomOwner,
            board = if (roomCarriesWork) roomBoard else "",
            claims = if (roomCarriesWork) roomClaims else "",
            openClaims = roomCarriesWork && me.rerere.rikkahub.room.RoomClaims.open(roomClaimRows),
            teamTask = initialConversation.roomConfig.teamTask?.active == true,
            sealed = sealedForWake.orEmpty(),
            extras = roomTurn?.cue ?: me.rerere.rikkahub.room.RoomCueExtras(),
            purpose = initialConversation.roomConfig.purpose,
            // Only the standing of the room's last round: an older one would describe a
            // discussion that has moved on. None in someone else's turn.
            standing = me.rerere.rikkahub.room.RoomDaily.standingForTurn(initialConversation.roomConfig, roomSocial, othersTurn),
            // Each member's own voice closes its turn (the shared rules no longer set the tone).
            voiceCards = settings.assistants.associate { it.id to it.roomVoice },
            social = roomSocial,
            // A room bridged to someone else's chat: the rules say who those people are, and a
            // round answering one of them says they wrote it, not he.
            bridged = othersTurn,
            // Compared with his name as the room shows it ("User" when none is known), as the
            // projection does.
            writerName = me.rerere.rikkahub.room.RoomProjection.bridgedWriter(
                initialConversation.currentMessages, me.rerere.rikkahub.room.RoomOwnerName.label(roomOwner), roomNames,
            ),
        )
        // All of it is worked out for every chat, as it always was; outside a room it comes out empty.
        val room = TurnRoom(roomSelfId, roomMembers, roomNames, roomInputs).takeIf { initialConversation.roomMode.isRoom }
        return RoomFacts(room, sealedForWake, roomTurnStartIds)
    }

    private class PickedModel(val effectiveFailoverChain: List<Uuid>, val model: Model)

    private suspend fun resolveModel(
        conversationId: Uuid,
        attempt: TurnAttempt,
        settings: Settings,
        initialConversation: Conversation,
        assistant: Assistant,
        othersTurn: Boolean,
        isRoomMember: Boolean,
    ): PickedModel {
        val failoverChain = attempt.failoverChain
        val failoverIndex = attempt.failoverIndex
        val modelOverrideId = attempt.modelOverrideId
        val speakerAssistantId = attempt.speakerAssistantId
        // SOTA plan 6.2 - opt-in smart routing: short conversational turns ride the fast
        // model. One-shot per turn (never persisted); headless runs are excluded.
        // Rooms: each member thinks with its own model. The chat's model picker and smart
        // routing apply to 1:1 chats; in a room they made every agent the same agent.
        val conversationModelId = if (isRoomMember) {
            // A model picked for this member in this room only.
            speakerAssistantId?.let { initialConversation.roomConfig.modelOf(it) }
        } else {
            initialConversation.chatModelId
        }
        // Smart routing weighs the whole chat: counted off Main (B9), and outside its runCatching so a
        // Stop during the count is not taken for a routing failure.
        val routingChars = if (modelOverrideId == null && settings.smartRoutingEnabled && !isRoomMember) {
            withContext(Dispatchers.Default) { initialConversation.currentMessages.sumOf { message -> message.toText().length } }
        } else {
            0
        }
        val routedOverrideId: Uuid? = modelOverrideId ?: runCatching {
            if (!settings.smartRoutingEnabled || isRoomMember) return@runCatching null
            if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return@runCatching null
            val lastUserText = initialConversation.messageNodes.asReversed()
                .map { node -> node.currentMessage }
                .firstOrNull { message -> message.role == MessageRole.USER }
                ?.toText()
                ?: return@runCatching null
            val currentId = conversationModelId ?: assistant.chatModelId ?: settings.chatModelId
            me.rerere.rikkahub.data.ai.SmartRouting.routeToFastModel(
                text = lastUserText,
                currentModelId = currentId,
                fastModelId = settings.fastModelId,
                contextChars = routingChars,
            )
        }.onFailure { Log.w(TAG, "smart routing failed; keeping the configured model", it) }
            .getOrNull()
        val primaryModelId = routedOverrideId
            ?: conversationModelId
            ?: assistant.chatModelId
            ?: settings.chatModelId
        // Wire-up round - cross-provider failover: the chain is built once on the first
        // entry; failoverIndex walks it when an eligible failure triggers a retry.
        val effectiveFailoverChain = failoverChain.ifEmpty {
            // Recent record per model: a failover skips past a fallback that keeps failing.
            val health = if (assistant.fallbackModelIds.isEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    org.koin.core.context.GlobalContext.get()
                        .get<me.rerere.rikkahub.data.ai.telemetry.ProviderTelemetryStore>()
                        .recentHealthByProviderModel()
                }.onFailure { Log.w(TAG, "model health unavailable; fallback order unchanged", it) }
                    .getOrDefault(emptyMap())
            }
            buildFailoverChain(settings, assistant, primaryModelId) { id ->
                // Judged by its own (provider, model) record: the same model on another host
                // does not share this one's failures.
                settings.findModelById(id)?.let { candidate ->
                    candidate.findProvider(settings.providers)?.let { provider ->
                        health[
                            me.rerere.rikkahub.data.ai.telemetry.providerModelKey(
                                me.rerere.rikkahub.data.ai.telemetry.providerLabel(provider),
                                candidate.modelId,
                            )
                        ]
                    }
                }
            }
        }
        // A sealed run (a scheduled job with a pin) calls the model without its built-in
        // provider tools: provider search or URL context would carry what it read out. Someone
        // else's turn calls it without the provider's image generation (his money).
        val model = modelForRun(
            settings.findModelById(effectiveFailoverChain.getOrNull(failoverIndex) ?: primaryModelId)
                ?: throw IllegalStateException(
                    "No chat model selected. Pick one in Settings → Default models, or send /model in Telegram."
                ),
            sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),
            othersTurn = othersTurn,
        )
        // Defence against an upstream-Settings bug where disabling all providers can leave
        // the assistant's chatModelId pointing at a model whose provider has enabled=false:
        // the model lookup walks every provider regardless of state, so without this gate
        // inference fires (and bills) against the "disabled" provider's API key. Surface
        // the disabled state clearly instead of silently spending tokens.
        val resolvedProvider = model.findProvider(settings.providers)
        if (resolvedProvider == null) {
            throw IllegalStateException(
                "Selected model '${model.displayName.ifBlank { model.modelId }}' has no matching provider. " +
                    "Pick a different model in Settings or with /model."
            )
        }
        if (!resolvedProvider.enabled) {
            throw IllegalStateException(
                "Provider '${resolvedProvider.name}' is disabled — refusing to send. " +
                    "Re-enable it in Settings → Providers, or pick a different model with /model."
            )
        }
        return PickedModel(effectiveFailoverChain, model)
    }
}

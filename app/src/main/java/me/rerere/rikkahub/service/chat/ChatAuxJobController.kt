package me.rerere.rikkahub.service.chat

import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.usage.generateBackgroundText
import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.rikkahub.service.titleFallbackFrom
import me.rerere.rikkahub.service.shouldWriteTitle
import me.rerere.rikkahub.service.titleModelFor
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.findModelById
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import kotlinx.coroutines.flow.update
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.util.Locale

/**
 * I8.2 - generated titles and the post-turn memory/commitment
 * extractions extracted from ChatService. Aux jobs are self-contained (repos + prompts);
 * it sees the engine only through [AuxHost] (B9).
 */
/** Same tag value as the pre-split code so logcat continuity is kept. */
private const val TAG = "ChatService"

private const val AUX_RETRY_COOLDOWN_MS = 10 * 60 * 1000L

internal class ChatAuxJobController(private val host: AuxHost) {
    // Aux retry cooldowns: a failing aux model (429, provider outage) used
    // to be re-tried once per user message because the gate is state-based (title blank)
    // and that state does not change on failure. After a failure the
    // same conversation waits AUX_RETRY_COOLDOWN_MS before trying again; any success clears
    // the entry. In-memory by design: a restart retries once, which is the right trade.
    private val titleRetryAfterMs = java.util.concurrent.ConcurrentHashMap<Uuid, Long>()

    /** One extraction per user turn, even across a reworded retry. */
    private val extractionGuard = ExtractionTurnGuard()
    // ---- 生成标题 ----

    internal suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false,
        sealed: Boolean = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),
    ) = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val shouldGenerate = when {
            force -> true
            // A failed title attempt backs off before the next message.
            (titleRetryAfterMs[conversationId] ?: 0L) > nowMs -> false
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        val fallback = titleFallbackFrom(conversation.currentMessages)

        suspend fun applyTitle(title: String?) {
            if (title.isNullOrBlank()) return
            // Live-first decision + field-targeted write (renameConversation
            // syncs the session and the FTS index). The old shape read a row up to a
            // streaming-persist interval behind and saved the whole object, reverting any
            // newer in-memory fields via the non-CAS update.
            val currentTitle = host.peekConversationState(conversationId)?.title
                ?: host.conversationRepo.getConversationById(conversationId)?.title
                ?: return
            if (!shouldWriteTitle(force, currentTitle)) return
            host.renameConversation(conversationId, title)
        }

        runCatching {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            val model = titleModelFor(settings, sealed)
                ?: run { applyTitle(fallback); return@runCatching }
            val provider = model.findProvider(settings.providers)
                ?: run { applyTitle(fallback); return@runCatching }
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) {
                applyTitle(fallback)
                return@runCatching
            }

            val providerHandler = host.providerManager.getProviderByType(provider)
            val result = providerHandler.generateBackgroundText(
                source = "title", conversationId = conversationId.toString(),
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                // Titles are one short line; cap the bill.
                params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel)
                    .copy(maxTokens = 512),
            )

            titleRetryAfterMs.remove(conversationId)
            applyTitle(result.message.toText().trim().ifBlank { fallback })
        }.onFailure {
            // Cancelled by the next message: not a failure, so no cooldown - the next message
            // tries again (a cooldown here left new chats untitled for ten minutes).
            if (!titleFailureCoolsDown(it)) throw it
            // Title generation is auxiliary — a failure here doesn't block the chat
            // and surfaces visibly as a blank conversation title in the list. Don't
            // push it onto the user-facing error stream: when the title model 429s,
            // the next message sees title.isBlank()==true, tries again, 429s again,
            // and the user gets a popup per message until they switch models. Log only,
            // to keep the surface quiet.
            // Cooldown: the next message must not immediately re-hit a
            // failing model (the popup is suppressed, the retry storm is now too).
            titleRetryAfterMs[conversationId] = System.currentTimeMillis() + AUX_RETRY_COOLDOWN_MS
            Log.w(TAG, "generateTitle failed", it)
            runCatching { applyTitle(fallback) }
                .onFailure { e -> Log.w(TAG, "generateTitle fallback apply failed", e) }
        }
    }

    /**
     * The intent check for a shell call waiting for approval ([me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck]):
     * the fast model, 200 tokens, 10 s. Advisory and quiet: any failure leaves the card as it was.
     */
    internal suspend fun checkShellIntent(conversationId: Uuid, messages: List<UIMessage>, tool: me.rerere.ai.ui.UIMessagePart.Tool) {
        val check = me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck
        if (!check.claim(tool.toolCallId)) return
        val owner = check.ownerText(messages) ?: return
        val command = check.commandOf(tool) ?: return
        try {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            val model = settings.findModelById(settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers)?.takeIf { it.enabled } ?: return
            val reply = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                host.providerManager.getProviderByType(provider).generateBackgroundText(
                    source = "intent_check", conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt = check.prompt(owner, command))),
                    params = backgroundTextGenerationParams(model).copy(maxTokens = 200),
                )
            } ?: return
            check.parse(reply.message.toText())?.let { verdict ->
                // A command that speaks to the checker cannot earn a plain "yes".
                check.results[tool.toolCallId] =
                    if (verdict.match == me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Match.YES && check.addressesChecker(command)) verdict.copy(match = me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Match.UNCLEAR)
                    else verdict
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "intent check failed", e)
        }
    }

    // ---- 生成建议 ----

    /**
     * Phase 9.4 - post-turn memory extraction. Runs only when the assistant has memory
     * enabled AND the global extraction toggle is on AND the conversation is not headless
     * (cron / sub-agent / workflow / Telegram runs must not self-write memories). One LLM
     * call over the last exchange, 15 s timeout, best-effort: failures are logged, never
     * user-facing. The model follows the compressModelId pattern - the
     * memoryExtractionModelId pref resolved against configured providers (no hardcoded
     * names), falling back to the fast model.
     */
    internal suspend fun extractMemoriesAfterTurn(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        headlessAtSchedule: Boolean = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        room: RoomExtractionView? = null,
    ) {
        runCatching {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            if (!me.rerere.rikkahub.data.ai.memory.shouldExtractMemories(
                    assistantMemoryEnabled = assistant.enableMemory,
                    extractionEnabled = settings.memoryExtractionEnabled,
                    isHeadless = headlessAtSchedule,
                )
            ) return
            // A retry of the same user turn never gets here: extractAfterTurn, the only caller,
            // holds the per-turn guard.
            val conversation = host.getConversationFlow(conversationId).value
            val input = extractionInput(
                conversation,
                includeToolResults = settings.memoryExtractionFromToolsEnabled,
                room = room,
            ) ?: return
            val exchange = input.exchange
            val model = settings.findModelById(settings.memoryExtractionModelId)
                ?: settings.findModelById(settings.fastModelId)
                ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val providerHandler = host.providerManager.getProviderByType(provider)
            val memoryAssistantId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            // Memory round (v36) - consolidation, model-side half: hand the extractor the
            // nearest existing memories so a correction/refinement becomes an UPDATE
            // instead of another near-duplicate (the cosine merge stays as the safety net).
            // Probe with the last USER message when available (the whole
            // exchange is a weak embedding probe), and offer more candidates than before.
            val probe = input.ownerText
                ?.take(1_000)
                ?: exchange.take(500)
            // Plan 1.5 - the memories the previous reply used are offered too: a correction of
            // one updates it instead of becoming a duplicate.
            val recalled = me.rerere.rikkahub.data.ai.memory.recalledIdsBefore(conversation)
            val existing = extractionOffers(memoryAssistantId, probe, recalled)
            val prompt = me.rerere.rikkahub.data.ai.memory.buildMemoryExtractionPrompt(exchange, existing)
            val reply = extractionReply("memory extraction") {
                providerHandler.generateBackgroundText(
                    source = "memory_extraction", conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt = prompt)),
                    // Extraction emits a small bounded JSON op list.
                    params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                        .copy(maxTokens = 2_048),
                ).message.toText()
            } ?: return
            val ops = me.rerere.rikkahub.data.ai.memory.parseExtractionOps(reply)
            if (ops.isEmpty()) return
            if (!extractionTurnStillCurrent(conversation.currentMessages, host.getConversationFlow(conversationId).value.currentMessages)) {
                Log.i(TAG, "memory extraction skipped: the message it read was edited or replaced meanwhile")
                return
            }
            // Only ids offered to the extractor may be updated: the prompt
            // promises "Ids may ONLY come from the list below", and an in-scope id the
            // extractor never saw must not overwrite an unseen record.
            // M7a - the reply says what it noted, with Undo and Edit under it.
            me.rerere.rikkahub.data.ai.memory.applyAndNote(
                ops = ops,
                offers = existing,
                memoryAssistantId = memoryAssistantId,
                sourceConversationId = conversationId.toString(),
                replyId = lastReplyId(conversation),
                repo = host.memoryRepository,
                journal = host.journalStore,
                provenanceBase = saidIn(conversationId),
                recalledIds = recalled.toSet(),
                ownerMessage = input.ownerText,
            )
        }.onFailure {
            Log.w(TAG, "extractMemoriesAfterTurn failed", it)
        }
    }

    /**
     * E6 - the second look at a reply that did things (see TaskCheck.kt). Fast model, tools off,
     * 300 tokens, 20 s; a finding goes under the reply as a "Check:" line it keeps in the chat.
     * Quiet: nothing is said when it all matches, and a failure leaves the reply as it was.
     */
    internal suspend fun checkTaskAnswer(conversationId: Uuid) {
        runCatching { checkTaskAnswerOnce(conversationId) }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "task check failed", it)
            }
    }

    private suspend fun checkTaskAnswerOnce(conversationId: Uuid) {
        run {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            if (!settings.displaySetting.checkTaskAnswers) return
            val conversation = host.getConversationFlow(conversationId).value
            val messages = conversation.currentMessages
            val reply = messages.lastOrNull()?.takeIf { it.role == me.rerere.ai.core.MessageRole.ASSISTANT } ?: return
            if (reply.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool && it.isPending }) return
            val request = messages.dropLast(1).lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }?.toText() ?: return
            val prompt = taskCheckPrompt(request, reply) ?: return
            val model = settings.findModelById(settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers)?.takeIf { it.enabled } ?: return
            val providerHandler = host.providerManager.getProviderByType(provider)
            val result = kotlinx.coroutines.withTimeoutOrNull(TASK_CHECK_TIMEOUT_MS) {
                providerHandler.generateBackgroundText(
                    source = "task_check", conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt = prompt)),
                    params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                        .copy(maxTokens = TASK_CHECK_MAX_TOKENS),
                )
            } ?: return
            val finding = taskCheckFinding(result.message.toText())
            if (finding == null) {
                Log.d(TAG, "task check: the reply matches what was done")
                return
            }
            host.mutexFor(conversationId).withLock {
                val current = host.getConversationFlow(conversationId).value
                val node = current.messageNodes.lastOrNull() ?: return
                val last = node.currentMessage
                // A newer turn started, or the reply changed: the check is about something else now.
                if (last.id != reply.id || host.isGenerating(conversationId)) return
                val checked = last.copy(
                    parts = last.parts + me.rerere.ai.ui.UIMessagePart.Text(
                        text = "**${host.context.getString(me.rerere.rikkahub.R.string.task_check_label)}** $finding",
                        metadata = TASK_CHECK_METADATA,
                    ),
                )
                host.saveConversation(
                    conversationId,
                    current.copy(
                        messageNodes = current.messageNodes.dropLast(1) +
                            node.copy(messages = node.messages.map { if (it.id == last.id) checked else it }),
                    ),
                )
            }
        }
    }

    /**
     * SOTA plan 2.1 - post-turn commitment extraction. Strict JSON contract; drafts land
     * in the ledger as OPEN rows with the source conversation attached. Best-effort aux
     * job: a failure never disturbs the turn.
     */
    internal suspend fun extractCommitmentsAfterTurn(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        headlessAtSchedule: Boolean = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        room: RoomExtractionView? = null,
    ) {
        runCatching {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            // Commitments have their OWN gate: extraction used to ride
            // the MEMORY master toggle + memory-extraction setting, so turning memory off
            // silently killed the ledger. Interactive-only (the headless guard) stays.
            if (headlessAtSchedule) return
            if (!settings.commitmentExtractionEnabled) return
            val conversation = host.getConversationFlow(conversationId).value
            val exchange = extractionInput(
                conversation,
                includeToolResults = settings.memoryExtractionFromToolsEnabled,
                room = room,
            )?.exchange ?: return
            val model = settings.findModelById(settings.memoryExtractionModelId)
                ?: settings.findModelById(settings.fastModelId)
                ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val providerHandler = host.providerManager.getProviderByType(provider)
            val result = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                providerHandler.generateBackgroundText(
                    source = "commitments", conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            prompt = me.rerere.rikkahub.data.commitments.buildCommitmentExtractionPrompt(exchange),
                        ),
                    ),
                    // Commitment drafts are a small bounded JSON list.
                    params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                        .copy(maxTokens = 2_048),
                )
            } ?: return
            val drafts = me.rerere.rikkahub.data.commitments.parseCommitments(result.message.toText())
            if (drafts.isEmpty()) return
            if (!extractionTurnStillCurrent(conversation.currentMessages, host.getConversationFlow(conversationId).value.currentMessages)) {
                Log.i(TAG, "commitment extraction skipped: the message it read was edited or replaced meanwhile")
                return
            }
            host.commitmentStore.addDrafts(
                drafts = drafts,
                sourceConversationId = conversationId.toString(),
            )
        }.onFailure {
            Log.w(TAG, "extractCommitmentsAfterTurn failed", it)
        }
    }

    /**
     * Merged post-turn extraction. When BOTH gates are on, memories and
     * commitments are extracted in ONE model round-trip (the two standalone calls used to
     * send the same exchange to the same model twice); single-gate turns keep their
     * dedicated prompt. Interactive-only, like both originals. A room round passes [room]: every
     * line names its speaker and only the owner's lines are a source (see roomExchangeText).
     */
    internal suspend fun extractAfterTurn(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        headlessAtSchedule: Boolean = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
        room: RoomExtractionView? = null,
    ) {
        // Incognito conversations never feed the extraction pipeline
        // (nor anything it derives).
        if (host.getConversationFlow(conversationId).value.isEphemeral) return
        // Nothing from a locked chat is drawn into memories or commitments.
        if (me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversationId.toString())) return
        runCatching {
            // Both original paths are interactive-only (shouldExtractMemories excludes
            // headless; the commitment path returns early) - same net behavior here. The one
            // exception is the owner's own Telegram DM: his words, though the bot's turn is headless.
            if (me.rerere.rikkahub.data.ai.memory.headlessSkipsExtraction(
                    headless = headlessAtSchedule,
                    ownerDirectChat = me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.contains(conversationId),
                    autoApproves = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId),
                )
            ) {
                return
            }
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            val wantMemories = me.rerere.rikkahub.data.ai.memory.shouldExtractMemories(
                assistantMemoryEnabled = assistant.enableMemory,
                extractionEnabled = settings.memoryExtractionEnabled,
                isHeadless = false,
            )
            val wantCommitments = settings.commitmentExtractionEnabled
            // A regenerate/retry re-enters here for the SAME user turn. The repository's dedupe is
            // exact-normalized + 0.85 lexical, so a reworded retry does not match what the previous
            // attempt stored and stacks a duplicate. One guard covers all three paths: memories and
            // commitments are each extracted once per user turn.
            val userTurnId = host.getConversationFlow(conversationId).value.currentMessages
                .lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER }
                ?.id?.toString()
            when (extractionGuard.pending(conversationId.toString(), userTurnId, wantMemories, wantCommitments)) {
                TurnExtraction.BOTH -> extractMerged(conversationId, assistant, room)
                TurnExtraction.MEMORIES -> extractMemoriesAfterTurn(conversationId, assistant, headlessAtSchedule = false, room = room)
                TurnExtraction.COMMITMENTS -> extractCommitmentsAfterTurn(conversationId, assistant, headlessAtSchedule = false, room = room)
                TurnExtraction.NONE -> if (wantMemories || wantCommitments) {
                    Log.i(TAG, "extraction already ran for user turn $userTurnId; skipping the retry")
                }
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w(TAG, "extractAfterTurn failed", it)
        }
    }

    /** The one-call path: both outputs from a single model round-trip. */
    private suspend fun extractMerged(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        room: RoomExtractionView? = null,
    ) {
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
        val conversation = host.getConversationFlow(conversationId).value
        val input = extractionInput(
            conversation,
            includeToolResults = settings.memoryExtractionFromToolsEnabled,
            room = room,
        ) ?: return
        val exchange = input.exchange
        val model = settings.findModelById(settings.memoryExtractionModelId)
            ?: settings.findModelById(settings.fastModelId)
            ?: return
        val provider = model.findProvider(settings.providers) ?: return
        if (!provider.enabled) return
        val providerHandler = host.providerManager.getProviderByType(provider)
        val memoryAssistantId = if (assistant.useGlobalMemory) {
            MemoryRepository.GLOBAL_MEMORY_ID
        } else {
            assistant.id.toString()
        }
        val probe = input.ownerText
            ?.take(1_000)
            ?: exchange.take(500)
        // The same offers as the memory-only path, A3's entity-linked ones and the rows the
        // previous reply used included.
        val recalled = me.rerere.rikkahub.data.ai.memory.recalledIdsBefore(conversation)
        val existing = extractionOffers(memoryAssistantId, probe, recalled)
        val prompt = me.rerere.rikkahub.data.ai.buildCombinedExtractionPrompt(exchange, existing)
        val reply = extractionReply("merged extraction") {
            providerHandler.generateBackgroundText(
                source = "memory_extraction", conversationId = conversationId.toString(),
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt = prompt)),
                params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                    .copy(maxTokens = 2_048),
            ).message.toText()
        } ?: return
        val (memOps, drafts) = me.rerere.rikkahub.data.ai.parseCombinedExtraction(reply)
        if (!extractionTurnStillCurrent(conversation.currentMessages, host.getConversationFlow(conversationId).value.currentMessages)) {
            Log.i(TAG, "merged extraction skipped: the message it read was edited or replaced meanwhile")
            return
        }
        if (memOps.isNotEmpty()) {
            // M7a - the default path says what it noted too ("Noted · Undo · Edit").
            me.rerere.rikkahub.data.ai.memory.applyAndNote(
                ops = memOps,
                offers = existing,
                memoryAssistantId = memoryAssistantId,
                sourceConversationId = conversationId.toString(),
                replyId = lastReplyId(conversation),
                repo = host.memoryRepository,
                journal = host.journalStore,
                provenanceBase = saidIn(conversationId),
                recalledIds = recalled.toSet(),
                ownerMessage = input.ownerText,
            )
        }
        if (drafts.isNotEmpty()) {
            host.commitmentStore.addDrafts(
                drafts = drafts,
                sourceConversationId = conversationId.toString(),
            )
        }
    }

    /**
     * Memory round (v36) - the stored memories a post-turn extraction may update: the nearest by
     * meaning or words plus those linked to someone the message names (A3), as the extractor is
     * shown them. Both post-turn paths use it; the merged one used to offer the nearest only.
     */
    private suspend fun extractionOffers(
        memoryAssistantId: String,
        probe: String,
        recalled: List<Int> = emptyList(),
    ): List<Pair<Int, String>> =
        try {
            val repo = host.memoryRepository
            val nearest = repo.extractionCandidates(
                memoryAssistantId,
                probe,
                me.rerere.rikkahub.data.ai.memory.MEMORY_OFFER_LIMIT,
            )
            // Plan 1.5/1.6 - forced offers: up to three rows the previous reply used, and the rows a
            // recent contradiction left labile ("(recently contradicted)"). Without them a
            // correction of a used row that ranked outside the nearest became a duplicate.
            val labileIds = forcedOfferLookup("labile rows") {
                repo.labileMemoryIds(memoryAssistantId, System.currentTimeMillis())
            }.orEmpty()
            val recalledRows = forcedOfferLookup("recalled rows") {
                repo.rowsInScope(memoryAssistantId, recalled)
            }.orEmpty()
            // Only the labile rows this exchange is about, by meaning first, by words where there is
            // no vector (chunks stay under SQLite's bound-variable limit).
            val labileRows = forcedOfferLookup("labile offers") {
                val rows = labileIds.chunked(500).flatMap { repo.rowsInScope(memoryAssistantId, it) }
                val cosine = if (rows.isEmpty()) null else forcedOfferLookup("labile similarity") {
                    repo.cosineToRows(probe, rows.map { it.id })
                }
                val floor = MemoryRepository.recallFloorFor(repo.embeddingModelId())
                me.rerere.rikkahub.data.ai.memory.relatedLabileRows(rows, probe, cosine, floor)
            }.orEmpty()
            // Offer the full stored text: a 200-char offer made the model rewrite the whole
            // record from a truncated view. A memory longer than an update may write is
            // offered read-only (extractionOffer).
            me.rerere.rikkahub.data.ai.memory.composeExtractionOffers(nearest, recalledRows, labileRows, labileIds.toSet())
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "extraction context lookup failed", e)
            emptyList()
        }

    /** A forced-offer lookup that fails leaves the nearest offers in place; logged. */
    private suspend fun <T> forcedOfferLookup(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "extraction $what lookup failed", e)
        null
    }

    /** Plan 1.5 - a post-turn batch is his own words in this chat unless an op says otherwise. */
    private fun saidIn(conversationId: Uuid) = me.rerere.rikkahub.data.ai.memory.belief.Provenance(
        source = me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.SAID,
        conversationId = conversationId.toString(),
    )

    /**
     * One extraction call, tried twice: a timeout or a reply with no JSON object in it used to lose
     * the turn's memories for good (the merged path did not even log it). Null after two misses.
     */
    private suspend fun extractionReply(label: String, call: suspend () -> String): String? {
        for (attempt in 1..EXTRACTION_ATTEMPTS) {
            val reply = kotlinx.coroutines.withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) { call() }
            when {
                reply == null -> Log.w(TAG, "$label timed out after ${EXTRACTION_TIMEOUT_MS / 1_000} s (try $attempt of $EXTRACTION_ATTEMPTS)")
                !me.rerere.rikkahub.data.ai.memory.extractionReplyReadable(reply) ->
                    Log.w(TAG, "$label reply held no JSON object, ${reply.length} chars (try $attempt of $EXTRACTION_ATTEMPTS)")
                else -> return reply
            }
        }
        Log.w(TAG, "$label missed $EXTRACTION_ATTEMPTS times; nothing saved for this turn")
        return null
    }

    /**
     * What a post-turn extraction reads, and his own words in it (the recall probe and the hedge
     * source). A room round labels every speaker and never reads a whisper (roomExchangeText).
     * Memories and commitments both read it, so a chat that read outside text gives either only
     * his own line. Built off the main thread: that check walks the whole chat.
     */
    private suspend fun extractionInput(
        conversation: Conversation,
        includeToolResults: Boolean,
        room: RoomExtractionView?,
    ): ExtractionInput? = withContext(Dispatchers.Default) {
        if (room != null) {
            me.rerere.rikkahub.data.ai.memory.roomExchangeText(
                conversation,
                hostId = room.hostId,
                names = room.names,
                ownerName = room.ownerName,
                includeToolResults = includeToolResults,
            )?.let { ExtractionInput(it.text, it.ownerText) }
        } else {
            me.rerere.rikkahub.data.ai.memory.lastExchangeText(conversation, includeToolResults = includeToolResults)
                ?.let { ExtractionInput(it, me.rerere.rikkahub.data.ai.memory.lastUserText(conversation)) }
        }
    }

    private class ExtractionInput(val exchange: String, val ownerText: String?)

    /** The reply a post-turn receipt goes under. */
    private fun lastReplyId(conversation: Conversation): String? =
        conversation.currentMessages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }?.id?.toString()

    /**
     * synthesize/refresh the "About the user" profile from the scope's
     * most important memories. The CURRENT profile is fed back in as input so manual edits
     * survive refinement. One cheap aux call; best-effort.
     */
    internal suspend fun refreshUserProfile(assistant: me.rerere.rikkahub.data.model.Assistant) {
        runCatching {
            if (!assistant.enableMemory) return
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            // Do NOT gate this on memoryExtractionEnabled.
            // That toggle means "stop recording new memories about me"; the profile is a
            // local read plus one cheap call, and turning extraction off used to freeze the
            // profile at its last synthesis while it kept being injected every turn.
            // Manual edits survive either way: the current profile is fed back as input.
            val scope = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            val current = host.memoryRepository.getUserProfile(scope)
            val builtAt = current?.let { host.memoryRepository.profileBuiltAt(it) }
            val all = host.memoryRepository.getMemoriesOfAssistant(scope)
            // What he deleted since the last build. No memory contradicts a deleted fact, so without
            // being told the model kept it.
            val removed = if (current == null) emptyList() else host.memoryRepository.deletedFacts(scope, sinceMs = builtAt ?: 0L)
            if (removed.isNotEmpty() && all.none { !me.rerere.rikkahub.data.ai.memory.isInsightMemory(it.tags) }) {
                // He deleted all there was: nothing to write a profile from, and no call to make. Only
                // a build's text is cleared: what he wrote himself is his, whatever he deleted.
                if (current != null && host.memoryRepository.profileWrittenByBuild(current)) {
                    host.memoryRepository.setUserProfile(scope, "")
                }
                return
            }
            // "Don't bring this up": the profile is injected every turn, so a quiet row stays out of it.
            val quietIds = try {
                host.memoryRepository.beliefs?.views(all.map { it.id })
                    ?.filterValues { it.quiet }?.keys.orEmpty()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "profile: quiet-row read failed", e)
                emptySet()
            }
            val memories = me.rerere.rikkahub.data.ai.profileInput(
                // Archived rows are no longer current, and nightly insights are summaries of the
                // rows already here: feeding either back made the profile restate stale or
                // second-hand material.
                all.filterNot { profileExcludes(it.tags) || it.id in quietIds },
                builtAt = builtAt,
            ).map { it.content }
            // Below the minimum a profile is not built, but one that exists still loses what he deleted.
            if (memories.size < me.rerere.rikkahub.data.ai.USER_PROFILE_MIN_MEMORIES && removed.isEmpty()) return
            val model = settings.findModelById(settings.memoryExtractionModelId)
                ?: settings.findModelById(settings.fastModelId)
                ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val providerHandler = host.providerManager.getProviderByType(provider)
            val result = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                providerHandler.generateBackgroundText(
                    source = "profile",
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            prompt = me.rerere.rikkahub.data.ai.buildUserProfileSynthesisPrompt(
                                memories = memories,
                                currentProfile = current?.content,
                                removed = removed,
                            ),
                        ),
                    ),
                    // Room for the whole 2,400-character cap: at 700 tokens a long profile ran
                    // out mid-sentence and was stored that way.
                    params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                        .copy(maxTokens = 1000),
                )
            } ?: return
            val text = result.message.toText().trim()
            if (text.isBlank()) return
            // A reply cut off by the token limit is trimmed back to its last whole sentence.
            val written = me.rerere.rikkahub.data.ai.synthesizedUserProfile(text, result.finishReason)
            val profile = host.memoryRepository.withoutDeletedFacts(scope, written, sinceMs = builtAt ?: 0L)
            // An answer that said only what he deleted: the profile stays as the delete left it.
            if (profile.isBlank()) return
            host.memoryRepository.setUserProfile(scope, profile, reason = "synthesis")
            if (removed.isNotEmpty() && current != null) host.memoryRepository.markProfileForgot(scope, before = current.content)
        }.onFailure { Log.w(TAG, "refreshUserProfile failed", it) }
    }

    /**
     * Memory SOTA program - shared op application for both capture paths (post-turn
     * extraction and compaction distillation): Add reconciles paraphrases into the richest
     * copy; Update respects the offered-id guard and carries the declared reason
     * ("update" | "conflict") into the revision trail.
     */
    /**
     * Memory SOTA program - compaction distillation: durable facts from a freshly created
     * compaction summary. Same gates as post-turn extraction (assistant memory + the
     * extraction toggle + non-headless); best-effort aux job, never user-facing on failure.
     */
    internal suspend fun distillMemoriesFromCompaction(
        conversationId: Uuid,
        assistant: me.rerere.rikkahub.data.model.Assistant,
        summary: String,
        headlessAtSchedule: Boolean = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
    ) {
        // Same incognito gate as post-turn extraction above. Compaction
        // distillation was the one memory writer without it.
        if (host.getConversationFlow(conversationId).value.isEphemeral) return
        // Nothing from a locked chat is drawn into memories or commitments.
        if (me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversationId.toString())) return
        // A chat that read outside text he has not cleared ("I trust this chat") is not distilled:
        // its summary retells that text as the chat's own, and post-turn extraction there reads
        // only his own words. The walk over the whole chat runs off the main thread.
        val messages = host.getConversationFlow(conversationId).value.currentMessages
        val outside = withContext(Dispatchers.Default) {
            me.rerere.rikkahub.data.ai.tools.ShellRisk.untrustedSourceInChat(messages)
        }
        if (outside != null) {
            Log.i(TAG, "compaction distillation skipped: the chat read outside text ($outside)")
            return
        }
        runCatching {
            val trimmed = summary.trim()
            if (trimmed.length < 80) return
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(host.settingsStore.settingsFlow)
            if (!me.rerere.rikkahub.data.ai.memory.shouldExtractMemories(
                    assistantMemoryEnabled = assistant.enableMemory,
                    extractionEnabled = settings.memoryExtractionEnabled,
                    isHeadless = headlessAtSchedule,
                )
            ) return
            val model = settings.findModelById(settings.memoryExtractionModelId)
                ?: settings.findModelById(settings.fastModelId)
                ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val providerHandler = host.providerManager.getProviderByType(provider)
            val memoryAssistantId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            val existing = runCatching {
                host.memoryRepository.searchForTool(
                    memoryAssistantId,
                    trimmed.take(500),
                    me.rerere.rikkahub.data.ai.memory.MEMORY_OFFER_LIMIT,
                )
            }.onFailure { Log.w(TAG, "distill context lookup failed", it) }
                .getOrNull().orEmpty()
                // Offer the FULL stored text (capped at EXTRACTION_MAX_CHARS),
                // matching the extraction path: a 200-char offer made the model rewrite the
                // whole record from a truncated view.
                .map { me.rerere.rikkahub.data.ai.memory.extractionOffer(it.id, it.content, it.tags) }
            val result = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                providerHandler.generateBackgroundText(
                    source = "memory_distillation", conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            prompt = me.rerere.rikkahub.data.ai.memory.buildSummaryDistillationPrompt(
                                trimmed.take(12_000),
                                existing,
                                deleted = host.memoryRepository.factsNotToSaveAgain(memoryAssistantId),
                            ),
                        ),
                    ),
                    // Distillation emits a bounded JSON op list.
                    params = backgroundTextGenerationParams(model, me.rerere.ai.core.ReasoningLevel.OFF)
                        .copy(maxTokens = 4_096),
                )
            } ?: return
            val ops = me.rerere.rikkahub.data.ai.memory.parseExtractionOps(result.message.toText())
            if (ops.isEmpty()) return
            me.rerere.rikkahub.data.ai.memory.applyMemoryOps(
                ops = ops,
                offeredIds = me.rerere.rikkahub.data.ai.memory.updatableOfferIds(existing),
                memoryAssistantId = memoryAssistantId,
                sourceConversationId = conversationId.toString(),
                repo = host.memoryRepository,
                journal = host.journalStore,
                // Plan 1.5 - read from a summary, not his own message: starts a little less sure.
                provenanceBase = saidIn(conversationId).copy(viaCompaction = true),
            )
        }.onFailure {
            Log.w(TAG, "distillMemoriesFromCompaction failed", it)
        }
    }
}

/**
 * How a room's post-round extraction reads the round: [hostId] owns untagged replies, [names] label
 * the members, [ownerName] labels his lines.
 */
internal data class RoomExtractionView(
    val hostId: Uuid,
    val names: Map<Uuid, String>,
    val ownerName: String,
)

/** A failed title request waits out a cooldown; one cancelled by the next message does not. */
internal fun titleFailureCoolsDown(failure: Throwable): Boolean = failure !is kotlin.coroutines.cancellation.CancellationException

/** Rows the "About the user" synthesis leaves out: archived ones and nightly insight summaries. */
internal fun profileExcludes(tags: String?): Boolean =
    me.rerere.rikkahub.data.ai.memory.isArchivedMemory(tags) ||
        me.rerere.rikkahub.data.ai.memory.INSIGHT_TAG in me.rerere.rikkahub.data.ai.memory.tagList(tags) ||
        // M2 - a row a newer one may have replaced never feeds the owner's profile.
        me.rerere.rikkahub.data.ai.memory.isSuspectStale(tags) ||
        // Memory plan 2.2 - a habit counted from what he did is data, not something he said about himself.
        me.rerere.rikkahub.data.ai.memory.memoryKindOf(tags) == me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND ||
        // Memory plan 3.4 - an idea (maybe parked or dropped) is not a fact about him.
        me.rerere.rikkahub.data.ai.memory.memoryKindOf(tags) == me.rerere.rikkahub.data.ai.memory.IDEA_KIND

private const val TASK_CHECK_TIMEOUT_MS = 20_000L
private const val TASK_CHECK_MAX_TOKENS = 300

/** A post-turn extraction call's time, and how many calls a turn gets before its memories are let go. */
private const val EXTRACTION_TIMEOUT_MS = 15_000L
private const val EXTRACTION_ATTEMPTS = 2

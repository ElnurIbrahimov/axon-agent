package me.rerere.rikkahub.data.ai.local

import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.llamacpp.ChatRequestMapper
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.toLocalString
import kotlin.uuid.Uuid

/**
 * One turn on a model on the phone: its prompt budget, and the chat's context as the turn sends it
 * (see [LocalContextStore]). Every request of the turn sends the same block and the same context on
 * the newest message, so the engine reuses its cache from one step to the next as well.
 */
internal class LocalTurn(
    val budget: LocalPromptBudget,
    private val store: LocalContextStore,
    conversationId: Uuid?,
    assistantId: Uuid,
    private val modelId: Uuid,
    private val historyIds: List<Uuid>,
    /** The settings the block depends on (see [LocalContextStore.begin]), kept with a block built now. */
    private val settings: String,
    kept: LocalContextStore.Block?,
    /**
     * This turn has something new to tell the newest message (a retry after a reflection): its notes
     * are written again even when the chat already goes on after it.
     */
    private val freshNotes: Boolean = false,
) {
    /** Where the chat's context is kept; null without a conversation (nothing is kept then). */
    private val key = conversationId?.let { LocalContextStore.Key(it, assistantId) }

    /** The chat's block, still in the engine's cache from an earlier turn; null when this turn builds it. */
    val keptBlock: String? = kept?.text

    /** The tools the chat shows its model, by name: ranked once, then the same every turn. */
    var toolNames: List<String>? = kept?.toolNames
        private set

    /** The tools the chat could use when [toolNames] were ranked. */
    var availableTools: Set<String>? = kept?.availableTools
        private set

    /** The memories of the block this turn built (kept in the store too, when there is a chat). */
    private var blockMemoryIds: Set<Int> = emptySet()

    /** The newest message's context, built by the turn's first request and re-sent by the rest. */
    private var turnTail: String? = null

    /** Whether the tool set must be ranked (again): none yet, or the tools the chat can use changed. */
    fun needsRanking(available: Set<String>): Boolean = toolNames == null || availableTools != available

    /**
     * Keeps [names], ranked over [available], as the tools the chat shows. Returns true when they
     * replace other names: the engine reads the whole prompt again then, and the caller builds the
     * chat's block again with them. The same names are kept with the block the chat has.
     */
    fun keepToolNames(names: List<String>, available: Set<String>): Boolean {
        val changed = toolNames != null && toolNames != names
        toolNames = names
        availableTools = available
        if (!changed) key?.let { store.keepTools(it, names, available) }
        return changed
    }

    /**
     * Builds the chat's block within [maxChars] (see [LocalPromptBudget.blockChars]): the style, the
     * memories (the profile, the rows and the journal, within what the rest leaves), recent chats,
     * and today's date, which it always carries. Returns its text and the memories it carries. It is
     * kept for later turns only when each of those memories came with a stamp to check it by.
     */
    suspend fun buildBlock(
        memory: AgentMemory,
        assistant: Assistant,
        memories: List<MemorySnapshot>,
        stylePrompt: String,
        recentChatsPrompt: String,
        maxChars: Int,
    ): Pair<String, List<Int>> {
        val dateLine = "Today is ${store.day().toLocalString(includeYear = true)}."
        // The block's own frame: the <context> tags and the line breaks between its parts.
        val frame = BLOCK_FRAME_CHARS + dateLine.length
        val style = stylePrompt.takeIf { it.length + frame <= maxChars }.orEmpty()
        var recent = recentChatsPrompt
        if (style.length + recent.length + frame > maxChars) recent = ""
        val room = maxChars - style.length - recent.length - frame
        val memoryBlock = if (assistant.enableMemory && room > 0) {
            memory.sizedPrompt(
                assistantId = assistant.id,
                useGlobalMemory = assistant.useGlobalMemory,
                memories = memories,
                maxChars = room,
            )
        } else {
            null
        }
        val text = buildString {
            val head = listOf(style + memoryBlock?.text.orEmpty(), recent)
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .trim()
            if (head.isNotEmpty()) {
                append(head)
                appendLine()
            }
            append(dateLine)
        }
        val ids = memoryBlock?.usedIds.orEmpty()
        blockMemoryIds = ids.toSet()
        // What the block's memories (and the profile) said as they were served: a later edit or
        // deletion stamps differently and the block is built again.
        val stamps = memoryBlock?.stamps.orEmpty()
        key?.let {
            if (ids.any { id -> id !in stamps }) {
                // A memory without a stamp could change unseen: the next turn builds the block again.
                store.drop(it)
            } else {
                store.keepBlock(
                    it,
                    LocalContextStore.Block(
                        text = text,
                        memoryIds = blockMemoryIds,
                        stamps = stamps,
                        toolNames = toolNames,
                        availableTools = availableTools,
                        modelId = modelId,
                        day = store.day(),
                        historyIds = historyIds,
                        settings = settings,
                        measured = budget.measured,
                        prefixTokens = budget.coldPrefixTokens,
                    ),
                )
            }
        }
        return text to ids
    }

    /**
     * The context of the newest message (the last user message of [request], as the request goes:
     * the earlier messages with the context they carry): the memories recalled for it that the
     * prompt does not carry yet (within [LocalPromptBudget.recallChars]), then [extras] (this turn's
     * notes, placeholder values, a draft plan). The prompt carries the block's memories and, when
     * [earlierContext], those that rode the earlier user messages the engine most likely still holds
     * (see [inWindow]); a memory that rode an older message may ride a new one again.
     *
     * Kept with that message, so later turns send it again exactly as it was last sent. While the
     * message is the last one (a regenerated answer) its memories stay as they were and only
     * [extras] are new. Once the chat goes on after it (a call to approve, a reply to continue, a
     * failover) the engine cached what follows after this context, so the whole of it is sent as it
     * was, unless the turn has something new to tell it ([freshNotes]). Returns the text and the
     * memories newly shown; the turn's later requests get the same text and no ids.
     */
    suspend fun tail(
        memory: AgentMemory,
        assistant: Assistant,
        memories: List<MemorySnapshot>,
        request: List<UIMessage>,
        extras: String,
        earlierContext: Boolean,
    ): Pair<String, List<Int>> {
        turnTail?.let { return it to emptyList() }
        val anchorAt = request.indexOfLast { it.role == MessageRole.USER }
        val anchor = request.getOrNull(anchorAt)
        val keptTail = if (key != null && anchor != null) store.tail(key, anchor.id) else null
        if (keptTail != null && anchorAt < request.lastIndex && !freshNotes) {
            turnTail = keptTail.text
            return keptTail.text to emptyList()
        }
        val recall: String
        val recallIds: Set<Int>
        val stamps: Map<Int, Int>
        if (keptTail != null) {
            recall = keptTail.recall
            recallIds = keptTail.memoryIds
            stamps = keptTail.stamps
        } else {
            val earlier = if (earlierContext && key != null) store.tailMemoryIds(key, inWindow(request, anchorAt)) else emptySet()
            val shown = blockMemoryIds + key?.let { store.blockMemoryIds(it) }.orEmpty() + earlier
            val fresh = memories.filterNot { it.id in shown }
            val messageChars = anchor?.parts?.filterIsInstance<UIMessagePart.Text>()?.sumOf { it.text.length } ?: 0
            val recallChars = budget.recallChars(messageChars)
            val recalled = if (assistant.enableMemory && fresh.isNotEmpty() && recallChars > 0) {
                memory.sizedPrompt(
                    assistantId = assistant.id,
                    useGlobalMemory = assistant.useGlobalMemory,
                    memories = fresh,
                    maxChars = recallChars,
                    memoriesOnly = true,
                )
            } else {
                null
            }
            recall = recalled?.text.orEmpty().trim()
            recallIds = recalled?.usedIds.orEmpty().toSet()
            stamps = recalled?.stamps.orEmpty()
        }
        val text = listOf(recall, extras.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        turnTail = text
        // A memory without a stamp could change unseen: such a context is sent with this turn only.
        if (key != null && anchor != null && recallIds.all { it in stamps }) {
            store.keepTail(key, anchor.id, LocalContextStore.Tail(recall, text, recallIds, stamps))
        }
        return text to if (keptTail != null) emptyList() else recallIds.toList()
    }

    /**
     * The user messages before [anchorAt] in [request] that the engine most likely still holds:
     * walking back from the newest message, those that fit, with everything after them, in what the
     * history may take of the prompt ([LocalPromptBudget.inputTokens] past the cold prefix).
     */
    private fun inWindow(request: List<UIMessage>, anchorAt: Int): List<Uuid> {
        val historyChars = (budget.inputTokens - budget.coldPrefixTokens).toLong() * LocalPromptBudget.CHARS_PER_TOKEN
        var used = 0L
        val ids = ArrayList<Uuid>()
        for (index in request.indices.reversed()) {
            val message = request[index]
            if (message.role == MessageRole.SYSTEM) continue
            used += requestChars(message)
            if (used > historyChars) break
            if (index < anchorAt && message.role == MessageRole.USER) ids += message.id
        }
        return ids
    }

    /**
     * [request] with the chat's [block] as the last part of its system message (a system message of
     * its own when there is none), and, when [earlierContext], each earlier message with the context
     * it was last sent with. The newest message gets its own through the wire builder.
     *
     * With [leadsFirstUser] the block's part is marked so that llama.cpp's request carries it at the
     * head of the first user message it keeps instead, before the context that message carries
     * ([ChatRequestMapper.leadsFirstUserMessage]): the system text and the tools are then the same
     * for every chat of the assistant, and so is the start a chat loads instead of reading it. It is
     * marked here rather than put on that message, because the provider trims whole turns from the
     * oldest and would take the block with the first one, and the wire builder replaces a leading
     * context on the newest message, which a chat's first message is. A room member's view is rebuilt
     * on every wake and keeps it in the system text.
     */
    fun attach(request: List<UIMessage>, block: String, earlierContext: Boolean, leadsFirstUser: Boolean = false): List<UIMessage> {
        fun part(text: String) = if (leadsFirstUser) ChatRequestMapper.leadsFirstUserMessage(text) else UIMessagePart.Text(text)
        val withBlock = if (request.firstOrNull()?.role == MessageRole.SYSTEM) {
            val system = request.first()
            listOf(system.copy(parts = system.parts + part("\n\n<context>\n$block\n</context>"))) + request.drop(1)
        } else {
            listOf(
                UIMessage(
                    role = MessageRole.SYSTEM,
                    parts = listOf(part("<context>\n$block\n</context>")),
                    isSynthetic = true,
                ),
            ) + request
        }
        if (!earlierContext || key == null) return withBlock
        val newest = withBlock.indexOfLast { it.role == MessageRole.USER }
        return withBlock.mapIndexed { index, message ->
            if (index == newest || message.role != MessageRole.USER) return@mapIndexed message
            val carried = store.tail(key, message.id)?.text?.takeIf { it.isNotBlank() } ?: return@mapIndexed message
            // The same shape the wire builder gives the newest message, so the bytes match.
            message.copy(parts = listOf(UIMessagePart.Text("<context>\n$carried\n</context>\n\n")) + message.parts)
        }
    }

    private companion object {
        /** "\n\n<context>\n", "\n</context>" and the line breaks between the block's parts. */
        const val BLOCK_FRAME_CHARS = 32
    }
}

/** About how many characters [message] takes in a request: its text, its tool calls and their results. */
private fun requestChars(message: UIMessage): Int = message.parts.sumOf { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.length
        is UIMessagePart.Tool -> part.toolName.length + part.input.length +
            part.output.sumOf { output -> (output as? UIMessagePart.Text)?.text?.length ?: 0 }
        else -> 0
    }
}

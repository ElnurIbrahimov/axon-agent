package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.insertSeparators
import androidx.paging.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.components.subagent.RemovedSubAgent
import me.rerere.rikkahub.ui.components.subagent.SubAgentPastRun
import me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

class ChatDrawerVM(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val chatService: ChatService,
    private val savedStateHandle: SavedStateHandle,
    private val messageFts: me.rerere.rikkahub.data.db.fts.MessageFtsManager,
    /** The run ledger: a teammate's desk lists its past runs from it. */
    private val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository,
) : ViewModel() {

    private val assistantIdFlow = settingsStore.settingsFlow
        .map { it.assistantId }
        .distinctUntilChanged()

    // 当前选中的文件夹筛选，null 表示「未归类」视图
    private val _selectedFolderId = MutableStateFlow<Uuid?>(null)
    val selectedFolderId: StateFlow<Uuid?> = _selectedFolderId.asStateFlow()

    // 重命名对话框的目标会话，跨抽屉的两个入口（菜单项 + 顶部标题点击）共享，
    // 保证两者打开同一个对话框、走同一条提交路径
    private val _conversationToRename = MutableStateFlow<Conversation?>(null)
    val conversationToRename: StateFlow<Conversation?> = _conversationToRename.asStateFlow()

    // 当前助手的文件夹列表（Room Flow，增删改自动刷新）
    val folders: StateFlow<List<Folder>> = assistantIdFlow
        .flatMapLatest { folderRepo.getFoldersOfAssistant(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Every room, across assistants (the drawer's Rooms section). */
    val rooms: StateFlow<List<Conversation>> = conversationRepo.observeRooms()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Creates an empty room of [members] (the first hosts) and returns its id. Any member without
     * a voice card or a role gets them drafted in the background. [kind] is what he picked (chat or
     * work), stored with the room; null makes a chat room.
     */
    suspend fun createRoom(members: List<Uuid>, purpose: String, kind: me.rerere.rikkahub.room.RoomKind? = null): Uuid {
        val host = members.first()
        val room = Conversation(
            assistantId = host,
            // Its name in the drawer too (the drawer's light rows carry no room config).
            title = purpose.trim(),
            messageNodes = emptyList(),
            participants = members,
            roomHostId = host,
            roomMode = me.rerere.rikkahub.room.RoomMode.MENTION,
            roomConfig = me.rerere.rikkahub.room.RoomConfig(purpose = purpose.trim(), kind = kind ?: me.rerere.rikkahub.room.RoomKind.SOCIAL),
        )
        conversationRepo.insertConversation(room)
        me.rerere.rikkahub.room.draftMissingRoomPersonas(chatService.appScope, members)
        return room.id
    }

    /** Flip the incognito marker on a conversation. */
    fun setEphemeral(conversationId: Uuid, ephemeral: Boolean) {
        viewModelScope.launch {
            runCatching { chatService.setConversationEphemeral(conversationId, ephemeral) }
                .onFailure { android.util.Log.w("ChatDrawerVM", "setEphemeral failed", it) }
        }
    }

    // Inline drawer search; a non-blank query searches titles across the
    // assistant (the folder chip scopes the browse view, not the search).
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    // The list searches once typing pauses (each keystroke used to run a full search).
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private val searchForList = _searchQuery.debounce { if (it.isBlank()) 0L else 250L }

    val conversations: Flow<PagingData<ConversationListItem>> =
        combine(assistantIdFlow, _selectedFolderId, searchForList) { assistantId, folderId, query ->
            Triple(assistantId, folderId, query.trim())
        }
            .flatMapLatest { (assistantId, folderId, query) ->
                when {
                    query.isNotEmpty() -> {
                        // Message text too, not titles only: a chat called "Daily brief" is
                        // found by what was said in it. Full-text hits come first-seen order.
                        val messageHits = runCatching {
                            messageFts.search(query, assistantId = assistantId.toString())
                                .map { it.conversationId }.distinct().take(MESSAGE_HIT_LIMIT)
                        }.getOrDefault(emptyList())
                        conversationRepo.searchConversationsOfAssistantPaging(assistantId, query, messageHits)
                    }

                    // Unfiled rooms have their own section above the list.
                    folderId == null ->
                        conversationRepo.getUnfiledConversationsOfAssistantPaging(assistantId)
                            .map { page -> page.filter { !it.roomMode.isRoom } }

                    else -> conversationRepo.getConversationsOfFolderPaging(folderId)
                }
            }
            .map { pagingData ->
                pagingData
                    .filter { showsInDrawer(it) }
                    .map { ConversationListItem.Item(it) }
                    .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
                        sectionSeparator(before, after)
                    }
            }
            .cachedIn(viewModelScope)

    val scrollIndex: Int get() = savedStateHandle["scrollIndex"] ?: 0
    val scrollOffset: Int get() = savedStateHandle["scrollOffset"] ?: 0

    init {
        // 助手切换时重置文件夹筛选，回到「聊天」视图，
        // 避免继续显示上一个助手文件夹内的会话（文件夹是助手内分组）
        viewModelScope.launch {
            assistantIdFlow.collect {
                _selectedFolderId.value = null
            }
        }
    }

    /** Full snapshot for the drawer's delete-undo affordance. */
    suspend fun fullConversation(id: Uuid): Conversation? = conversationRepo.getConversationById(id)

    /**
     * Undo: brings back a chat deleted moments ago, and returns the id it is back under. The bin
     * holds the exact copy (header, every version, room board), and its restore drops an empty
     * session a stopped reply left behind, so Undo goes through it; the restore itself takes the
     * entry out of the bin. The snapshot is only for a chat that was never binned (incognito).
     */
    suspend fun restoreConversation(conversation: Conversation): Uuid {
        chatService.restoreFromBin(conversation.id)?.let { return it }
        chatService.restoreConversation(conversation)
        return conversation.id
    }

    // The chat he just deleted, while its Undo shows. Here, not in the drawer: the drawer of a
    // deleted open chat leaves with its screen, and its Undo went with it.
    private val _undoDeleted = MutableStateFlow<Conversation?>(null)
    val undoDeleted: StateFlow<Conversation?> = _undoDeleted.asStateFlow()

    /**
     * He deleted [conversation] himself (the drawer or the chat's own Delete): it waits 30 days in
     * "Recently deleted" and its Undo shows for 7 seconds. Runs in the view model, so leaving the
     * screen cannot cut the delete short. False when the delete failed and the chat is still there.
     */
    suspend fun deleteChat(conversation: Conversation): Boolean = viewModelScope.async {
        try {
            val snapshot = fullConversation(conversation.id)
            val assistantName = settingsStore.settingsFlow.value.getAssistantById(conversation.assistantId)?.name.orEmpty()
            chatService.deleteConversation(conversation, ChatBinNote(ChatBinReason.DELETED, assistantName))
            _undoDeleted.value = snapshot
            if (snapshot != null) {
                viewModelScope.launch {
                    delay(DELETE_UNDO_MS)
                    // A newer delete keeps its own 7 seconds.
                    if (_undoDeleted.value === snapshot) _undoDeleted.value = null
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ChatDrawerVM", "deleting chat ${conversation.id} failed", e)
            false
        }
    }.await()

    /** Undo for the chat just deleted: back through the drawer's undo, then [onRestored] with the id it is back under. */
    fun undoDelete(onRestored: (Uuid) -> Unit = {}) {
        val snapshot = _undoDeleted.value ?: return
        _undoDeleted.value = null
        viewModelScope.launch {
            try {
                onRestored(restoreConversation(snapshot))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDrawerVM", "undoing the delete of ${snapshot.id} failed", e)
            }
        }
    }

    /** How many chats wait in "Recently deleted" (the drawer row shows only when some do). */
    val binCount: StateFlow<Int> = conversationRepo.observeBinCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    fun binEntries(): Flow<List<me.rerere.rikkahub.data.db.entity.ChatBinListRow>> = conversationRepo.observeBin()

    /**
     * Brings a chat back from "Recently deleted", then [onRestored] with the id it is back under.
     * Runs in the view model, so closing the sheet mid-restore does not cut it short.
     */
    fun restoreFromBin(id: Uuid, onRestored: (Uuid) -> Unit) {
        // Back from the bin, so its delete Undo must not put the snapshot in a second time.
        _undoDeleted.value = undoAfterBinRestore(_undoDeleted.value, id)
        viewModelScope.launch {
            try {
                chatService.restoreFromBin(id)?.let(onRestored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDrawerVM", "restore from the chat bin failed for $id", e)
            }
        }
    }

    private val _memoryBins = MutableStateFlow<List<DeletedAssistantMemories>>(emptyList())

    /** Deleted assistants' memories waiting in "Recently deleted", listed beside their chats. */
    val memoryBins: StateFlow<List<DeletedAssistantMemories>> = _memoryBins.asStateFlow()

    /** Reads [memoryBins] again (the bin sheet opens). */
    fun loadMemoryBins() {
        viewModelScope.launch {
            try {
                val listed = settingsStore.settingsFlowRaw.first().assistants.mapTo(HashSet()) { it.id.toString() }
                // Its chats in the bin carry its name; an assistant without chats has none to show.
                val names = conversationRepo.observeBin().first()
                    .filter { ChatBinReason.of(it.reason) == ChatBinReason.ASSISTANT_DELETED && it.assistantName.isNotBlank() }
                    .associate { it.assistantId to it.assistantName }
                _memoryBins.value = chatService.memoryRepository.deletedAssistantPoolsInBin(listed).map { pool ->
                    DeletedAssistantMemories(pool.assistantId, names[pool.assistantId], pool.count, pool.deletedAt)
                }.sortedByDescending { it.deletedAt }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDrawerVM", "deleted assistants' memories unreadable", e)
            }
        }
    }

    /**
     * Brings [bin] back: into the assistant's own pool if it is listed again, else into the shared
     * pool, each memory tagged with where it came from. [onDone] gets how many came back and
     * whether they went to the shared pool.
     */
    fun restoreMemoryBin(bin: DeletedAssistantMemories, onDone: (count: Int, intoShared: Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                val listed = settingsStore.settingsFlowRaw.first().assistants.mapTo(HashSet()) { it.id.toString() }
                val into = deletedAssistantMemoryTarget(bin.assistantId, listed)
                val count = chatService.memoryRepository.restorePoolFromBin(bin.assistantId, into, note = deletedAssistantNote(bin.name))
                _memoryBins.value = _memoryBins.value.filterNot { it.assistantId == bin.assistantId }
                onDone(count, into != bin.assistantId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDrawerVM", "restoring the memories of ${bin.assistantId} failed", e)
            }
        }
    }

    /** "Delete forever": the entry and the files only it used go. */
    fun deleteForever(id: Uuid) {
        viewModelScope.launch {
            try {
                chatService.deleteFromBinForever(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ChatDrawerVM", "deleting $id from the chat bin failed", e)
            }
        }
    }

    fun saveScrollPosition(index: Int, offset: Int) {
        savedStateHandle["scrollIndex"] = index
        savedStateHandle["scrollOffset"] = offset
    }

    fun selectFolder(folderId: Uuid?) {
        _selectedFolderId.value = folderId
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val assistantId = assistantIdFlow.first()
            folderRepo.createFolder(assistantId, trimmed)
        }
    }

    fun renameFolder(folderId: Uuid, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            folderRepo.renameFolder(folderId, trimmed)
        }
    }

    /**
     * 删除文件夹。若文件夹内有正在生成回复的会话，拒绝删除并返回 false（UI 层据此提示用户）。
     */
    fun deleteFolder(folderId: Uuid): Boolean {
        if (chatService.hasGeneratingConversationInFolder(folderId)) {
            return false
        }
        viewModelScope.launch {
            // 经 ChatService 删除：会同步清空活跃 session 内存态的 folderId，避免整对象保存写回已删文件夹
            chatService.deleteFolder(folderId)
            if (_selectedFolderId.value == folderId) {
                _selectedFolderId.value = null
            }
        }
        return true
    }

    fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        viewModelScope.launch {
            // 经 ChatService 移动：活跃会话会先同步内存态，避免后续整对象保存覆盖 folder_id
            chatService.moveConversationToFolder(conversationId, folderId)
        }
    }

    fun requestRenameConversation(conversation: Conversation) {
        _conversationToRename.value = conversation
    }

    fun dismissRenameConversation() {
        _conversationToRename.value = null
    }

    fun renameConversation(conversationId: Uuid, title: String) {
        val trimmed = title.trim()
        _conversationToRename.value = null
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            // 经 ChatService 重命名：活跃会话会先同步内存态，避免后续整对象保存覆盖标题
            chatService.renameConversation(conversationId, trimmed)
        }
    }

    // ---- Team: the current assistant's sub-agents (the drawer's roster and its sheets) ----

    /** Every sub-agent run as it happens; each roster row and desk reads its own. */
    val subAgentLive: StateFlow<Map<String, MemberLive>> = SubAgentLive.members

    /**
     * Saves [profile] on [assistantId]'s crew, new or edited, with its crew member in the same write
     * ([SubAgentRosterOps.saveCrewSeat]; [opened] is what the sheet showed when it opened); the
     * first one switches crew helpers on. False when it could not be saved, or the lead is gone.
     */
    suspend fun saveSubAgent(assistantId: Uuid, profile: SubAgentProfile, opened: SubAgentProfile? = null): Boolean = try {
        var saved = false
        settingsStore.update { settings ->
            SubAgentRosterOps.saveCrewSeat(settings, assistantId, profile, opened)?.also { saved = true } ?: settings
        }
        saved
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        android.util.Log.w("ChatDrawerVM", "could not save the crew of $assistantId", error)
        false
    }

    fun setSubAgentEnabled(assistantId: Uuid, id: Uuid, enabled: Boolean) {
        viewModelScope.launch {
            updateAssistant(assistantId) { assistant -> SubAgentRosterOps.edit(assistant, id) { it.copy(enabled = enabled) } }
        }
    }

    /** "Add a crew member" asked for from the chat's options: the chat page shows the add sheet while it is true. */
    val addCrewMember = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Takes teammate [id] off the team; what was removed comes back for Undo (null if nothing was). */
    suspend fun removeSubAgent(assistantId: Uuid, id: Uuid): RemovedSubAgent? {
        var removed: RemovedSubAgent? = null
        val saved = updateAssistant(assistantId) { assistant ->
            val (next, gone) = SubAgentRosterOps.remove(assistant, id)
            removed = gone
            next
        }
        return if (saved) removed else null
    }

    fun restoreSubAgent(assistantId: Uuid, removed: RemovedSubAgent) {
        viewModelScope.launch { updateAssistant(assistantId) { SubAgentRosterOps.restore(it, removed) } }
    }

    /** Teach: one line added to the teammate's lessons (the last ten are kept). */
    fun teachSubAgent(assistantId: Uuid, id: Uuid, lesson: String) {
        viewModelScope.launch {
            updateAssistant(assistantId) { assistant ->
                SubAgentRosterOps.edit(assistant, id) { it.copy(lessons = SubAgentRosterOps.teach(it.lessons, lesson)) }
            }
        }
    }

    fun forgetSubAgentLesson(assistantId: Uuid, id: Uuid, index: Int) {
        viewModelScope.launch {
            updateAssistant(assistantId) { assistant ->
                SubAgentRosterOps.edit(assistant, id) { it.copy(lessons = SubAgentRosterOps.forget(it.lessons, index)) }
            }
        }
    }

    /**
     * Teammate [agentId]'s recent runs from the ledger: its rows carry the teammate's id in their
     * metadata, so a text search finds them and [SubAgentRosterOps.pastRunsOf] keeps the exact ones.
     */
    suspend fun recentSubAgentRuns(agentId: Uuid): List<SubAgentPastRun> =
        SubAgentRosterOps.pastRunsOf(agentRunRepo.search(agentId.toString(), RUN_SCAN_LIMIT), agentId)

    /** One write through the settings store's lock; false (logged) when it could not be saved. */
    private suspend fun updateAssistant(assistantId: Uuid, change: (Assistant) -> Assistant): Boolean = try {
        settingsStore.update { settings ->
            settings.copy(assistants = settings.assistants.map { if (it.id == assistantId) change(it) else it })
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        android.util.Log.w("ChatDrawerVM", "could not save the team of $assistantId", error)
        false
    }
}

/** How many chats the sidebar takes from the message full-text search. */
private const val MESSAGE_HIT_LIMIT = 200

/** How long the drawer offers Undo for a chat he deleted. */
private const val DELETE_UNDO_MS = 7_000L

/** Ledger rows a desk scans for one teammate's runs. */
private const val RUN_SCAN_LIMIT = 30

/**
 * The drawer lists the owner's chats: not the throwaway ones skill drafting and skill tests run
 * in, and not sub-agent runs. Scheduled-job chats stay.
 */
internal fun showsInDrawer(conversation: Conversation): Boolean =
    !me.rerere.rikkahub.service.AppOrigin.isHiddenFromDrawer(conversation.title)

/**
 * The delete Undo left once [restoredId] came back from "Recently deleted": that chat's own Undo
 * would put its snapshot back over the restored chat.
 */
internal fun undoAfterBinRestore(undo: Conversation?, restoredId: Uuid): Conversation? =
    undo?.takeIf { it.id != restoredId }

/** A deleted assistant's memories in "Recently deleted": its pool, its name when known, how many, and when. */
data class DeletedAssistantMemories(val assistantId: String, val name: String?, val count: Int, val deletedAt: Long)

/**
 * Where a deleted assistant's memories go back to. Its own pool when it is listed again (a restored
 * backup brought it back). Otherwise the shared pool: the chat bin brings its chats back under the
 * current assistant, not the assistant itself, and the shared pool is the one every memory page
 * shows, so what he restores is never again in a pool nothing lists.
 */
internal fun deletedAssistantMemoryTarget(pool: String, listedAssistantIds: Set<String>): String =
    if (pool in listedAssistantIds) pool else me.rerere.rikkahub.data.repository.MemoryRepository.GLOBAL_MEMORY_ID

/** The tag a deleted assistant's memory carries in the shared pool: whose it was. */
internal fun deletedAssistantNote(name: String?): String =
    name?.trim()?.takeIf { it.isNotEmpty() }?.let { "from $it" } ?: "deleted assistant"

/**
 * Whether the chat page's Undo opens the restored chat. Only from the new chat that took a
 * deleted open chat's place: it holds nothing he wrote (at most the assistant's preset
 * messages). A chat he is reading (another one was deleted from the sidebar) stays open, and the
 * restored one is back in the list.
 */
internal fun undoOpensRestoredChat(open: Conversation, presets: List<me.rerere.ai.ui.UIMessage> = emptyList()): Boolean =
    open.messageNodes.none { it.role == me.rerere.ai.core.MessageRole.USER } ||
        // In-app presets start with a message of his: a chat holding exactly them is a stand-in too.
        presets.isNotEmpty() &&
        open.currentMessages.map { it.role to it.toText() } == presets.map { it.role to it.toText() }

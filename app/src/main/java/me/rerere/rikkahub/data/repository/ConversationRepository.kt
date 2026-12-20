package me.rerere.rikkahub.data.repository

import androidx.paging.filter
import me.rerere.rikkahub.data.lock.toggledLocks
import me.rerere.rikkahub.data.lock.LockedChats
import android.database.sqlite.SQLiteBlobTooBigException
import android.util.Log
import androidx.core.net.toUri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.FtsSyncGuard
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.fts.mergeSearchResults
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationTitleRow
import me.rerere.rikkahub.data.db.dao.ConversationCompactionDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.favorite.FavoriteReclaim
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.NodeFingerprint
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinListRow
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.ai.memory.MessageEmbeddingService
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.PlacedNode
import me.rerere.rikkahub.data.model.flattenBranches
import me.rerere.rikkahub.data.model.rebuildBranches
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.escapeLikeWildcards
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val conversationCompactionDAO: ConversationCompactionDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val messageEmbeddingService: MessageEmbeddingService,
) {
    companion object {
        private const val TAG = "ConversationRepository"
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    /** "Recently deleted" chats (see [ChatBinStore]). */
    private val chatBin = ChatBinStore(database)

    /**
     * The [fileUrls] a chat still points at. A binned chat's files count as in use: Restore
     * brings it back with them.
     */
    suspend fun referencedFileUrls(fileUrls: Collection<String>): Set<String> = referencedFileUrls(database, fileUrls)

    /** Every file name a chat (live or in the bin) or a chat wallpaper points at, in one pass. */
    suspend fun referencedFileNames(): Set<String> = referencedFileNames(database)

    /** One batched title lookup for provenance surfaces: a single query instead of N loads. */
    suspend fun getTitlesByIds(ids: List<String>): List<ConversationTitleRow> =
        conversationDAO.getTitlesByIds(ids)

    /**
     * SOTA round - FTS + message-embedding refresh for one conversation. FTS is awaited (it
     * backs search); the embedding write is fire-and-forget inside the service.
     */
    private suspend fun refreshSearchIndexes(conversation: Conversation) {
        // Incognito conversations never feed another surface: keep them out
        // of the FTS + embedding indexes entirely (search is a cross-conversation
        // surface), and lazily drop any legacy rows written before this gate existed.
        if (conversation.isEphemeral) {
            messageFtsManager.deleteConversation(conversation.id.toString())
            messageEmbeddingService.forgetConversation(conversation.id.toString())
            return
        }
        messageFtsManager.indexConversation(conversation)
        messageEmbeddingService.enqueueConversation(conversation)
        messageEmbeddingService.pruneDeletedMessages(conversation)
    }

    /**
     * Full-protocol round - re-index a single conversation by id. Used by the boot heal for
     * [FtsSyncGuard] ids left behind by a process death between a conversation commit and
     * its FTS index write. Returns false when the conversation no longer exists.
     */
    suspend fun reindexConversation(conversationId: Uuid): Boolean {
        val entity = conversationDAO.getConversationById(conversationId.toString()) ?: return false
        val nodes = loadMessageNodes(entity.id)
        refreshSearchIndexes(conversationEntityToConversation(entity, nodes))
        return true
    }

    /**
     * Heal a crash between a conversation delete commit and its
     * index deletes: [reindexConversation] returns false for a missing conversation, so
     * the orphaned FTS/embedding rows are dropped instead (nothing else reconciles them).
     */
    suspend fun dropOrphanedIndexRows(conversationId: Uuid) {
        messageFtsManager.deleteConversation(conversationId.toString())
        messageEmbeddingService.forgetConversation(conversationId.toString())
    }

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        // No N+1: one entity query + one batched node/favorite
        // read for every recent conversation instead of loadMessageNodes() per row.
        val entities = recentOwnChats(assistantId, limit)
        val nodesByConversation = loadMessageNodesBatch(entities.map { it.id })
        return entities.map { entity ->
            conversationEntityToConversation(entity, nodesByConversation[entity.id].orEmpty())
        }
    }

    /**
     * The owner's recent chats of [assistantId], newest first: no locked, incognito or
     * machine-made ones (a job's or sub-agent's run, an automation). Messages are not loaded.
     */
    suspend fun recentOwnChats(assistantId: Uuid, limit: Int): List<me.rerere.rikkahub.data.db.entity.ConversationEntity> {
        // At a cold start the locked list may not be read yet; an empty set then is not
        // "nothing is locked", so nothing is listed until it is.
        if (!LockedChats.awaitLoaded()) return emptyList()
        return conversationDAO.getRecentOwnConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit + LockedChats.ids.value.size,
        ).filter { isOwnChat(it) }.take(limit)
    }

    private fun isOwnChat(entity: me.rerere.rikkahub.data.db.entity.ConversationEntity): Boolean =
        !LockedChats.isLocked(entity.id) && !entity.isEphemeral &&
            !me.rerere.rikkahub.service.AppOrigin.isMachineChatTitle(entity.title)

    /**
     * The most recently updated conversations of every assistant, with their messages.
     * [ownOnly] leaves out incognito and machine-made chats BEFORE the limit, so a night of
     * job runs cannot push the owner's own chats out.
     */
    suspend fun getRecentConversationsAll(limit: Int, ownOnly: Boolean = false): List<Conversation> {
        if (!LockedChats.awaitLoaded()) return emptyList()
        val entities = (if (ownOnly) conversationDAO.recentOwnAll(limit + LockedChats.ids.value.size)
            else conversationDAO.recentAll(limit + LockedChats.ids.value.size))
            .filter { if (ownOnly) isOwnChat(it) else !LockedChats.isLocked(it.id) }.take(limit)
        val nodesByConversation = loadMessageNodesBatch(entities.map { it.id })
        return entities.map { entity ->
            conversationEntityToConversation(entity, nodesByConversation[entity.id].orEmpty())
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.filter { !LockedChats.isLocked(it.id) }.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.filter { !LockedChats.isLocked(it.id) }.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(folderId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfFolderPaging(folderId.toString()) }
    ).flow.map { pagingData ->
        pagingData.filter { !LockedChats.isLocked(it.id) }.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = escapeLikeWildcards(titleKeyword)
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString()),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    /** Conversation ids whose newest message node still holds a tool call waiting on him. */
    suspend fun getConversationIdsWithPendingTool(): List<String> =
        messageNodeDAO.conversationIdsWithPendingTool()

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(escapeLikeWildcards(titleKeyword))
            .map { flow ->
                flow.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(escapeLikeWildcards(titleKeyword)) }
    ).flow.map { pagingData ->
        pagingData.filter { !LockedChats.isLocked(it.id) }.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), escapeLikeWildcards(titleKeyword))
            .map { flow ->
                flow.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(
        assistantId: Uuid,
        titleKeyword: String,
        messageHitIds: List<String> = emptyList(),
    ): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                if (messageHitIds.isEmpty()) {
                    conversationDAO.searchConversationsOfAssistantPaging(
                        assistantId.toString(),
                        escapeLikeWildcards(titleKeyword)
                    )
                } else {
                    conversationDAO.searchConversationsOfAssistantWithMessagesPaging(
                        assistantId.toString(),
                        escapeLikeWildcards(titleKeyword),
                        messageHitIds,
                    )
                }
            }
        ).flow.map { pagingData ->
            pagingData.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else null
    }

    /**
     * The conversation's own row (title, room mode and config, flags) without its messages, for a
     * check that reads none: [getConversationById] loads every message node.
     */
    suspend fun getConversationShell(uuid: Uuid): Conversation? =
        conversationDAO.getConversationById(uuid.toString())?.let { conversationEntityToConversation(it, emptyList()) }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun getCompaction(conversationId: Uuid): ConversationCompaction? =
        conversationCompactionDAO.getByConversationId(conversationId.toString())?.let { entity ->
            ConversationCompaction(
                conversationId = Uuid.parse(entity.conversationId),
                summary = entity.summary,
                tailStartNodeId = entity.tailStartNodeId?.let(Uuid::parse),
                sourceEndNodeId = Uuid.parse(entity.sourceEndNodeId),
                summaryModelId = Uuid.parse(entity.summaryModelId),
                isAuto = entity.isAuto,
                sourceTokenEstimate = entity.sourceTokenEstimate,
                createdAt = Instant.ofEpochMilli(entity.createdAt),
            )
        }

    suspend fun upsertCompaction(compaction: ConversationCompaction) {
        conversationCompactionDAO.upsert(
            ConversationCompactionEntity(
                conversationId = compaction.conversationId.toString(),
                summary = compaction.summary,
                tailStartNodeId = compaction.tailStartNodeId?.toString(),
                sourceEndNodeId = compaction.sourceEndNodeId.toString(),
                summaryModelId = compaction.summaryModelId.toString(),
                isAuto = compaction.isAuto,
                sourceTokenEstimate = compaction.sourceTokenEstimate,
                createdAt = compaction.createdAt.toEpochMilli(),
            )
        )
    }

    suspend fun clearCompaction(conversationId: Uuid) {
        conversationCompactionDAO.deleteByConversationId(conversationId.toString())
    }

    suspend fun insertConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        if (updateSearchIndex) {
            // Full-protocol round - crash-safe index heal: the index runs after the commit
            // (deliberate), so mark before the write and clear after the index lands; boot
            // re-indexes whatever ids are left.
            FtsSyncGuard.markPending(conversation.id.toString())
        }
        val synced = database.withTransaction {
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        // Remembered only once the rows are committed: a rolled-back write must not be trusted.
        rememberSynced(conversation.id.toString(), synced)
        if (updateSearchIndex) {
            refreshSearchIndexes(conversation)
            FtsSyncGuard.clearPending(conversation.id.toString())
        }
    }

    suspend fun updateConversation(
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ) {
        if (updateSearchIndex) {
            FtsSyncGuard.markPending(conversation.id.toString())
        }
        val synced = database.withTransaction {
            // The unread marks are written on their own (reply done, chat opened): keep them.
            conversationDAO.update(
                conversationToConversationEntity(conversation)
                    .keepingReadMarks(conversationDAO.readMarks(conversation.id.toString()))
            )
            // 2026-10-03 perf round - diff-sync instead of delete-all + reinsert-all: a
            // streaming snapshot (twice per second while generating) now writes only the
            // changed rows instead of every node in the conversation.
            syncMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        // Only a committed save is remembered. A failed one (full storage, a write error at
        // commit) left no entry, so the next save compares every row with the database and
        // writes what this one could not.
        rememberSynced(conversation.id.toString(), synced)
        if (updateSearchIndex) {
            refreshSearchIndexes(conversation)
            FtsSyncGuard.clearPending(conversation.id.toString())
        }
    }

    /**
     * With [bin] (a delete he made himself) the chat waits 30 days in "Recently deleted": its
     * header and every node row are parked in the same transaction, its files and room board stay.
     * Incognito chats and machine deletes (no [bin]) are gone at once, as before. Returns the fresh
     * id an older bin entry under the same id was moved to, if there was one.
     */
    suspend fun deleteConversation(conversation: Conversation, bin: ChatBinNote? = null): Uuid? {
        lastSyncNodes.remove(conversation.id.toString())
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        // The stored row for the bin: a sidebar row or a live session can lack header fields.
        val stored = when {
            bin == null || fullConversation.isEphemeral -> null
            fullConversation !== conversation -> fullConversation
            else -> getConversationById(conversation.id)
        }
        val binned = bin != null && stored != null && !stored.isEphemeral
        // A second delete of a chat already gone (a stale chat screen after the web companion
        // deleted it): the first delete's bin entry still needs the chat's files and room board.
        val alreadyGone = bin != null && !fullConversation.isEphemeral && stored == null
        // Join the FTS crash guard like the save path does: a
        // process death between the commit and the index/embedding deletes used to orphan
        // search rows with no recorded id (the boot heal only replays marked ids; the
        // missing-conversation arm now drops the rows instead of re-indexing).
        FtsSyncGuard.markPending(conversation.id.toString())
        val movedTo = database.withTransaction {
            val moved = if (binned) chatBin.keep(binEntry(stored!!, fullConversation, bin!!)) else null
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
            purgeConversationLinks(database, conversation.id.toString(), keepRoomBoard = binned || alreadyGone)
            moved
        }
        // message_fts is a derived index over the same rows: only touch it after the
        // authoritative delete has committed, so a failed/rolled-back transaction can't
        // leave the conversation still present but unsearchable (matches insert/update,
        // which already index only after their transaction completes).
        messageFtsManager.deleteConversation(conversation.id.toString())
        messageEmbeddingService.forgetConversation(conversation.id.toString())
        // The command ledger holds this chat's commands and their full output.
        runCatching {
            me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.forgetConversation(conversation.id.toString())
        }.onFailure { Log.w(TAG, "exec job cleanup failed for ${conversation.id}", it) }
        FtsSyncGuard.clearPending(conversation.id.toString())
        // Incognito files go at once; the rest wait in the trash for the undo window. A binned
        // chat keeps its files in place until its entry is deleted for good. Checked after the
        // commit: a file another chat or a bin entry still points at stays, so a machine delete
        // cannot trash a binned chat's files either.
        if (!binned && !alreadyGone) {
            val stillUsed = referencedFileUrls(fullConversation.fileUrls)
            val unused = fullConversation.fileUrls.filterNot { it in stillUsed }
            filesManager.deleteChatFiles(unused.map { it.toUri() }, immediate = fullConversation.isEphemeral)
        }
        // L03-02 - favorites point at node ref keys with no FK; reclaim them with the chat so
        // a deleted conversation's stars cannot resurface in the list or a backup merge.
        FavoriteReclaim.forConversation(favoriteDAO, conversation.id.toString())
        return movedTo?.let(Uuid::parse)
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ): List<MessageSearchResult> {
        if (!LockedChats.awaitLoaded()) return emptyList()
        // SOTA round - hybrid: keyword FTS always; when an embedding model is configured the
        // semantic arm supplements it with meaning-based hits that share no words with the
        // query (flagged as semanticOnly for UI/tool consumers). Failure of the semantic arm
        // degrades to the keyword result, never to an error.
        val ftsResults = messageFtsManager.search(keyword, sort, assistantId?.toString())
        val semantic = runCatching {
            messageEmbeddingService.searchSemantic(keyword, assistantId = assistantId?.toString())
        }.getOrElse { e ->
            Log.w(TAG, "semantic search failed: ${e.message}", e)
            emptyList()
        }
        return mergeSearchResults(ftsResults, semantic, sort).filter { !LockedChats.isLocked(it.conversationId) }
    }

    private fun binEntry(stored: Conversation, live: Conversation, note: ChatBinNote) = ChatBinEntity(
        conversationId = stored.id.toString(),
        assistantId = stored.assistantId.toString(),
        assistantName = note.assistantName,
        title = stored.title,
        messageCount = stored.messageNodes.size,
        conversationJson = encodeBinHeader(stored),
        // fileUrls includes the stashed versions' files.
        fileUrls = JsonInstant.encodeToString((stored.fileUrls + live.fileUrls).toList()),
        deletedAt = System.currentTimeMillis(),
        reason = note.reason.wire,
    )

    /** The binned chat's header (no nodes); a header that no longer decodes falls back to the list row. */
    suspend fun binHeader(conversationId: Uuid): Conversation? =
        database.chatBinDao().byId(conversationId.toString())?.let(::decodeBinHeader)

    /**
     * Puts a binned chat back under [header] and re-indexes it for search. Returns the id it is
     * back under (a fresh one when a live chat holds its id), or null when it is not in the bin.
     */
    suspend fun restoreFromBin(conversationId: Uuid, header: Conversation): Uuid? {
        val id = conversationId.toString()
        FtsSyncGuard.markPending(id)
        val target = chatBin.putBack(id) { target ->
            conversationToConversationEntity(header.copy(id = Uuid.parse(target), messageNodes = emptyList()))
        }
        if (target == null) {
            FtsSyncGuard.clearPending(id)
            return null
        }
        FtsSyncGuard.markPending(target)
        lastSyncNodes.remove(target)
        val restored = Uuid.parse(target)
        reindexConversation(restored)
        FtsSyncGuard.clearPending(target)
        FtsSyncGuard.clearPending(id)
        return restored
    }

    /** The video tasks of [conversationId] still rendering (pending or running at the provider). */
    suspend fun unfinishedVideoTasks(conversationId: Uuid): List<String> =
        database.videoGenTaskDao().forConversation(conversationId.toString())
            .filter { it.status == me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity.STATUS_PENDING || it.status == me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity.STATUS_RUNNING }
            .map { it.id }

    /** Drops a bin entry; with [dropFiles] its files no other chat uses are deleted for good. */
    suspend fun forgetBinEntry(conversationId: Uuid, dropFiles: Boolean) {
        val urls = chatBin.forget(conversationId.toString())
        if (!dropFiles || urls.isEmpty()) return
        val stillUsed = referencedFileUrls(urls)
        val unused = urls.filterNot { it in stillUsed }
        if (unused.isEmpty()) return
        withContext(Dispatchers.IO) {
            filesManager.deleteChatFiles(unused.map { it.toUri() }, immediate = true)
        }
    }

    /** Bin entries past their 30 days. */
    suspend fun expiredBinIds(nowMs: Long): List<Uuid> =
        chatBin.expiredIds(nowMs).mapNotNull { id ->
            runCatching { Uuid.parse(id) }
                .onFailure { Logging.log(CONVERSATION_REPOSITORY_TAG, "bin entry \"$id\" is not a chat id; skipped: ${it.message}") }
                .getOrNull()
        }

    fun observeBin(): Flow<List<ChatBinListRow>> = database.chatBinDao().observeList()

    fun observeBinCount(): Flow<Int> = database.chatBinDao().observeCount()

    /** SOTA round - one-shot title search for the unified search page (chats arm). */
    suspend fun searchConversationsByTitle(
        searchText: String,
        assistantId: String? = null,
    ): List<LightConversationEntity> =
        conversationDAO.searchConversationsByTitle(escapeLikeWildcards(searchText), assistantId)
            .filter { !LockedChats.isLocked(it.id) }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        messageFtsManager.deleteAll()
        // Also reset the message-embedding cache so the bounded backfill
        // re-embeds under the CURRENT model (the skip key used to refuse every row).
        messageEmbeddingService.resetAll()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val nodes = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes)
            refreshSearchIndexes(conversation)
            onProgress(index + 1, total)
        }
    }

    /**
     * After a restore. The restored database carries its own keyword index and message
     * embeddings, so only a missing (empty) keyword index is rebuilt, incognito chats left out.
     * Embeddings are never wiped here: they are keyed by model, so a changed model re-embeds
     * through the backfill. Returns how many conversations were indexed.
     */
    suspend fun rebuildSearchIndexIfMissing(): Int {
        val allIds = conversationDAO.getAllIds()
        if (!needsKeywordReindex(messageFtsManager.hasRows(), allIds.size)) return 0
        var indexed = 0
        allIds.forEach { id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEach
            if (entity.isEphemeral) return@forEach
            messageFtsManager.indexConversation(conversationEntityToConversation(entity, loadMessageNodes(entity.id)))
            indexed++
        }
        return indexed
    }

    /**
     * Repair the FTS5 search index when SQLite reports a malformed inverted index. Drops
     * the message_fts virtual table (frees the corrupted index pages, DELETE alone won't),
     * recreates it via the shared schema, then re-indexes every conversation. Returns the
     * number of conversations re-indexed so the Doctor can report progress.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        messageFtsManager.dropAndRecreate()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val nodes = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes)
            refreshSearchIndexes(conversation)
            onProgress(index + 1, total)
        }
        return total
    }

    /** Rebuilds every ordinary index once. Only the search index repair runs it, never a normal start. */
    suspend fun reindexAll() = withContext(Dispatchers.IO) {
        database.openHelper.writableDatabase.execSQL("REINDEX")
    }

    /** The database file's schema version; -1 when it cannot be read (Doctor's db.version row). */
    suspend fun databaseVersion(): Int = withContext(Dispatchers.IO) {
        runCatching { database.openHelper.readableDatabase.version }.getOrDefault(-1)
    }

    /** SQLite's integrity check, its first line ("ok" when sound); null when it gave none. */
    suspend fun integrityCheck(): String? = withContext(Dispatchers.IO) {
        database.openHelper.readableDatabase
            .query("PRAGMA integrity_check;")
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    /** How many chats have a stored summary (Doctor's compaction row). */
    suspend fun countCompactions(): Int = conversationCompactionDAO.countAll()

    /**
     * The ids of [assistantId]'s chats, locked and incognito ones included. Deleting an assistant
     * goes through them one by one, each chat loading only its own messages.
     */
    suspend fun conversationIdsOfAssistant(assistantId: Uuid): List<Uuid> =
        conversationDAO.idsOfAssistant(assistantId.toString()).mapNotNull { id ->
            runCatching { Uuid.parse(id) }
                .onFailure { Logging.log(CONVERSATION_REPOSITORY_TAG, "chat \"$id\" is not a chat id; skipped: ${it.message}") }
                .getOrNull()
        }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions),
            isPinned = conversation.isPinned,            isEphemeral = conversation.isEphemeral,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            chatModelId = encodeChatModelId(conversation.chatModelId),
            memoryEnabled = encodeMemoryEnabled(conversation.memoryEnabled),
            wallpaper = conversation.wallpaper ?: "",
            // audit/rooms (P1) - membership is stored on the conversation row; the message
            // nodes only carry per-turn speaker tags.
            participants = encodeParticipants(conversation.participants),
            roomMode = encodeRoomMode(conversation.roomMode),
            roomHostId = encodeRoomHostId(conversation.roomHostId),
            roomConfig = me.rerere.rikkahub.room.RoomConfig.encode(conversation.roomConfig),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            isEphemeral = conversationEntity.isEphemeral,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            chatModelId = decodeChatModelId(conversationEntity.chatModelId),
            memoryEnabled = decodeMemoryEnabled(conversationEntity.memoryEnabled),
            wallpaper = conversationEntity.wallpaper.ifEmpty { null },
            participants = decodeParticipants(conversationEntity.participants),
            roomMode = decodeRoomMode(conversationEntity.roomMode),
            roomHostId = decodeRoomHostId(conversationEntity.roomHostId),
            roomConfig = me.rerere.rikkahub.room.RoomConfig.decode(conversationEntity.roomConfig),
        )
    }

    /** Every room's id and settings JSON (locked ones left out). */
    suspend fun roomConfigs(): List<Pair<String, String>> = conversationDAO.roomConfigRows()
        .filter { !LockedChats.isLocked(it.id) }
        .map { it.id to it.roomConfig }

    /**
     * Some room has its morning standup switched on, locked rooms included (one unlocked later
     * must find the hourly check already armed). With none, the check is not armed at all.
     */
    suspend fun anyRoomStandup(): Boolean = conversationDAO.roomConfigRows()
        .any { me.rerere.rikkahub.room.RoomConfig.decode(it.roomConfig).standupHour != null }

    /** Every room's id, title and settings, live (locked ones left out). */
    fun observeRoomConfigs(): Flow<List<me.rerere.rikkahub.data.db.dao.RoomConfigRow>> = conversationDAO.observeRoomConfigRows()
        .map { rows -> rows.filter { !LockedChats.isLocked(it.id) } }

    /** Every room (locked ones left out), newest first. */
    fun observeRooms(): Flow<List<Conversation>> = conversationDAO.observeRooms()
        .map { rows -> rows.filter { !LockedChats.isLocked(it.id) }.map(::conversationSummaryToConversation) }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.filter { !LockedChats.isLocked(it.id) }.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    /** Locks or unlocks a chat; the lists showing it reload without it (or with it back). */
    suspend fun setLocked(conversationId: Uuid, locked: Boolean, persist: suspend (List<String>) -> Unit) {
        val id = conversationId.toString()
        val next = toggledLocks(LockedChats.ids.value.toList(), id, locked)
        LockedChats.replace(next.toSet())
        persist(next)
        conversationDAO.touch(id)
    }

    suspend fun togglePinStatus(conversationId: Uuid) {
        // Single atomic UPDATE: avoids the read->write TOCTOU that existed when
        // we read isPinned with getConversationById() and then flipped it.
        conversationDAO.togglePinStatus(conversationId.toString())
    }

    /** Column-scoped pin write (callers pair it with the live-session CAS). */
    suspend fun updatePinStatus(conversationId: Uuid, pinned: Boolean) {
        conversationDAO.updatePinStatus(conversationId.toString(), pinned)
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    /**
     * Phase A full-protocol round - persist the per-conversation memory override as a
     * single-column update (same rationale as [updateConversationFolderId]: a whole-row save
     * from a stale base would revert it). The drawer toggle previously mutated only the
     * in-memory session, so the 5s-idle eviction silently restored the old value on reopen
     * and memory kept injecting into a chat the user had switched it off for.
     */
    suspend fun updateConversationMemoryEnabled(conversationId: Uuid, enabled: Boolean?) {
        conversationDAO.updateMemoryEnabled(
            id = conversationId.toString(),
            memoryEnabled = encodeMemoryEnabled(enabled),
        )
    }

    /**
     * 单列更新会话标题。刻意不走 [updateConversation]：抽屉列表项来自
     * [LightConversationEntity] 投影，messageNodes 为空，若传入 updateConversation
     * 会把消息节点全部删除重建，等于清空聊天记录。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
        messageFtsManager.updateConversationTitle(conversationId.toString(), title)
    }

    /** A reply finished; [read] when the chat was on screen, else the sidebar shows the unread dot. */
    suspend fun markReplyDone(conversationId: Uuid, read: Boolean) =
        conversationDAO.markReplyDone(conversationId.toString(), System.currentTimeMillis(), read)

    /** U6 - when the chat last finished a reply and when it was last read. */
    suspend fun readMarks(conversationId: Uuid) = conversationDAO.readMarks(conversationId.toString())

    /** The chat was opened: its unread dot goes. */
    suspend fun markRead(conversationId: Uuid) =
        conversationDAO.markRead(conversationId.toString(), System.currentTimeMillis())

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            unread = entity.replyDoneAt > entity.lastReadAt,
            participants = decodeParticipants(entity.participants),
            roomMode = decodeRoomMode(entity.roomMode),
            roomHostId = decodeRoomHostId(entity.roomHostId),
            isEphemeral = entity.isEphemeral,
        )
    }

    /**
     * Batched counterpart of [loadMessageNodes] for list/removal
     * surfaces: 1 node query + 1 favorites query for the WHOLE id set (vs 2 per conversation).
     * Rows whose blob cannot be decoded are dropped individually, like the paged path.
     */
    private suspend fun loadMessageNodesBatch(conversationIds: List<String>): Map<String, List<MessageNode>> {
        if (conversationIds.isEmpty()) return emptyMap()
        val wanted = conversationIds.toSet()
        val favoriteNodeIds = favoriteDAO.getRefKeysByType("node")
            .mapNotNull { ref ->
                // ref_key format: node:<conversationId>:<nodeId>
                val rest = ref.removePrefix("node:")
                val separator = rest.indexOf(':')
                if (separator <= 0) return@mapNotNull null
                val conversationId = rest.substring(0, separator)
                if (conversationId !in wanted) return@mapNotNull null
                runCatching { Uuid.parse(rest.substring(separator + 1)) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            }
            .toSet()
        return buildMessageNodesByConversation(
            entities = messageNodeDAO.getNodesOfConversations(conversationIds),
            favoriteNodeIds = favoriteNodeIds,
            onDropped = { nodeId, failure ->
                // Pure helper stays JVM-testable; the Android
                // logging hook is injected here instead of inside the decode loop.
                Log.e(TAG, "loadMessageNodesBatch: dropping unreadable node $nodeId", failure)
            },
        )
    }

    /**
     * Conversations loaded with rows left out (unreadable blob, undecodable JSON). Their saves
     * never delete nodes: the in-memory copy lacks the skipped rows, and the save's diff used to
     * delete them for good.
     */
    private val partiallyLoaded: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        // Decoding a long chat's message JSON is the slow part of opening it; it used to run
        // on whichever thread called (the chat screen's main thread), freezing the open.
        return withContext(Dispatchers.Default) {
            fun toMessageNode(entity: MessageNodeEntity): MessageNode {
                val messages = JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
                val nodeId = Uuid.parse(entity.id)
                return MessageNode(
                    id = nodeId,
                    messages = messages,
                    selectIndex = entity.selectIndex,
                    branched = entity.branched,
                    isFavorite = favoriteNodeIds.contains(nodeId)
                )
            }

            // One node whose JSON no longer decodes used to throw out of the whole load, and the
            // chat could not be opened at all. It is left out (and the chat marked partly loaded).
            fun decodeOrSkip(entity: MessageNodeEntity): MessageNode? = try {
                toMessageNode(entity)
            } catch (e: IllegalArgumentException) {
                // SerializationException and a bad id are both IllegalArgumentException.
                Log.e(TAG, "loadMessageNodes: skipping undecodable node ${entity.id} (conversationId=$conversationId)", e)
                partiallyLoaded += conversationId
                null
            }

            // Fallback for when a whole pageSize-row page fails to decode (a corrupt blob or
            // bad cursor state somewhere in the window): retry one row at a time so only the
            // row(s) that actually can't be read are dropped, instead of silently discarding
            // the entire page like the old `offset += pageSize; continue` did. Returns the
            // number of node_index positions consumed, always pageSize unless the
            // conversation's data ends inside the window, which the caller MUST use to
            // advance its OFFSET-based pagination; advancing by the recovered count instead
            // would re-read rows already added to `nodes` on the next iteration.
            suspend fun recoverPageRowByRow(
                offset: Int,
                pageSize: Int,
                nodes: MutableList<Pair<MessageNodeEntity, MessageNode>>,
                fetch: suspend (limit: Int, offset: Int) -> List<MessageNodeEntity>,
            ): Int {
                for (i in 0 until pageSize) {
                    val rowOffset = offset + i
                    val row = try {
                        fetch(1, rowOffset)
                    } catch (e: SQLiteBlobTooBigException) {
                        Log.e(TAG, "loadMessageNodes: dropping unreadable node (conversationId=$conversationId, position=$rowOffset)", e)
                        partiallyLoaded += conversationId
                        continue
                    } catch (e: IllegalStateException) {
                        Log.e(TAG, "loadMessageNodes: dropping unreadable node (conversationId=$conversationId, position=$rowOffset)", e)
                        partiallyLoaded += conversationId
                        continue
                    }
                    if (row.isEmpty()) return i
                    val entity = row.single()
                    decodeOrSkip(entity)?.let { nodes.add(entity to it) }
                }
                return pageSize
            }

            suspend fun readAll(
                fetch: suspend (limit: Int, offset: Int) -> List<MessageNodeEntity>,
            ): List<Pair<MessageNodeEntity, MessageNode>> {
                val nodes = mutableListOf<Pair<MessageNodeEntity, MessageNode>>()
                var offset = 0
                val pageSize = 64
                while (true) {
                    val page = try {
                        fetch(pageSize, offset)
                    } catch (e: SQLiteBlobTooBigException) {
                        Log.e(TAG, "loadMessageNodes: page failed to decode (conversationId=$conversationId, offset=$offset, pageSize=$pageSize); retrying row-by-row", e)
                        val consumed = recoverPageRowByRow(offset, pageSize, nodes, fetch)
                        offset += consumed
                        if (consumed < pageSize) break else continue
                    } catch (e: IllegalStateException) {
                        Log.e(TAG, "loadMessageNodes: page failed to decode (conversationId=$conversationId, offset=$offset, pageSize=$pageSize); retrying row-by-row", e)
                        val consumed = recoverPageRowByRow(offset, pageSize, nodes, fetch)
                        offset += consumed
                        if (consumed < pageSize) break else continue
                    }
                    if (page.isEmpty()) break
                    page.forEach { entity -> decodeOrSkip(entity)?.let { nodes.add(entity to it) } }
                    offset += page.size
                }
                return nodes
            }

            val shown = readAll { limit, offset -> messageNodeDAO.getNodesOfConversationPaged(conversationId, limit, offset) }
            val stashed = readAll { limit, offset -> messageNodeDAO.getStashedNodesOfConversationPaged(conversationId, limit, offset) }
            if (stashed.isEmpty()) {
                shown.map { it.second }
            } else {
                rebuildBranches((shown + stashed).map { (entity, node) -> entity.placed(node) })
            }
        }
    }

    /**
     * Encode-skip cache. [syncMessageNodes] used to re-encode EVERY node's
     * message list on every streaming snapshot (twice per second) just to byte-compare
     * against the persisted rows. Message lists are replaced via copy() (verified: no
     * in-place mutation anywhere), so a node whose list is still the exact instance we
     * encoded last sync needs no encode, no read and no write: that fast path trusts this
     * map and never looks at the database. So an entry is stored only after the save's
     * transaction has committed (see [rememberSynced]), and [syncMessageNodes] takes the
     * entry out before it starts: a failed save leaves none, and the next one compares every
     * row with the database. Rows whose list changed are still compared with the stored text.
     * The map is small-bounded and evicted on delete.
     */
    private val lastSyncNodes = ConcurrentHashMap<String, Map<String, SyncedNode>>()

    /** Writes every row of a fresh chat and returns what was written, for [rememberSynced]. */
    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>): Map<String, SyncedNode> {
        val placed = nodes.flattenBranches()
        val entities = placed.map { row ->
            MessageNodeEntity(
                id = row.node.id.toString(),
                conversationId = conversationId,
                nodeIndex = row.index,
                messages = JsonInstant.encodeToString(row.node.messages),
                selectIndex = row.node.selectIndex,
                branchOwner = row.owner?.toString(),
                branched = row.node.branched,
            )
        }
        messageNodeDAO.insertAll(entities)
        // The seed for the encode-skip cache: what we just wrote.
        return placed.mapIndexed { i, row ->
            row.node.id.toString() to SyncedNode(
                row.index, row.node.selectIndex, row.node.messages, entities[i].messages,
                owner = row.owner?.toString(), branched = row.node.branched,
            )
        }.toMap()
    }

    /**
     * 2026-10-03 perf round - diff-sync message_node rows against [nodes]: delete rows whose
     * id vanished, insert new ids, update changed rows. Unlike [saveMessageNodes] (kept for
     * the fresh-insert path), an unchanged node costs a read-compare but no write, and a
     * streaming tail-grow costs exactly one UPDATE. Returns what the rows hold afterwards, for
     * [rememberSynced] once the transaction has committed.
     */
    private suspend fun syncMessageNodes(conversationId: String, nodes: List<MessageNode>): Map<String, SyncedNode> {
        // Taken out, not just read: if this save fails, no entry is left to vouch for rows
        // that were never written.
        val cache = lastSyncNodes.remove(conversationId)
        val existing = messageNodeDAO.nodeFingerprints(conversationId)
        // Fetch row content only where identity cannot decide the
        // diff: cold cache, identity mismatch, or a different message-list instance.
        // The hot streaming path (warm cache, unchanged siblings) now loads no content
        // at all instead of every row's full encoded messages on every save.
        val existingById = existing.associateBy { it.id }
        val contentNeeded = ArrayList<String>()
        nodes.flattenBranches().forEach { row ->
            val id = row.node.id.toString()
            if (existingById[id] == null) return@forEach
            val cached = cache?.get(id)
            val decidedByIdentity = cached != null && cached.sameRow(row)
            if (!decidedByIdentity) contentNeeded += id
        }
        val contentById = if (contentNeeded.isEmpty()) {
            emptyMap()
        } else {
            contentNeeded.chunked(NODE_CONTENT_FETCH_CHUNK)
                .flatMap { chunk -> messageNodeDAO.nodeMessagesByIds(chunk) }
                .associate { it.id to it.messages }
        }
        val plan = computeNodeSyncPlan(conversationId, existing, nodes, cache, contentById)
        if (plan.deleteIds.isNotEmpty() && conversationId in partiallyLoaded) {
            Log.w(TAG, "syncMessageNodes: $conversationId was loaded with rows left out; keeping ${plan.deleteIds.size} stored nodes")
        } else if (plan.deleteIds.isNotEmpty()) {
            plan.deleteIds.chunked(NODE_SYNC_DELETE_CHUNK).forEach { chunk ->
                messageNodeDAO.deleteByIds(chunk)
                // L03-02 - a removed node's star must go with it (favorites carry no FK).
                FavoriteReclaim.forNodes(favoriteDAO, conversationId, chunk)
            }
        }
        if (plan.insert.isNotEmpty()) {
            messageNodeDAO.insertAll(plan.insert)
        }
        plan.update.forEach { entity -> messageNodeDAO.update(entity) }
        return plan.nextCache
    }

    /** Stores what a save wrote; the caller runs this only after its transaction committed. */
    private fun rememberSynced(conversationId: String, synced: Map<String, SyncedNode>) {
        if (lastSyncNodes.size > 8) {
            // Bounded hygiene: conversations rarely all stay hot; a dropped entry costs one
            // read-compare of each row on that chat's next save, never correctness.
            lastSyncNodes.keys.firstOrNull()?.let(lastSyncNodes::remove)
        }
        lastSyncNodes[conversationId] = synced
    }
}

/** SQLite's default bind-variable limit is 999; keep delete chunks well under it. */
private const val NODE_SYNC_DELETE_CHUNK = 500

/** SQLite variable-limit-safe chunk for on-demand content fetches. */
private const val NODE_CONTENT_FETCH_CHUNK = 500

/** What the repository encoded for a node at its last successful sync. */
internal data class SyncedNode(
    val nodeIndex: Int,
    val selectIndex: Int,
    val messages: List<UIMessage>,
    val encoded: String,
    val owner: String? = null,
    val branched: Boolean = false,
) {
    /** Same place, version, flags and the exact message list instance as [row]. */
    fun sameRow(row: PlacedNode): Boolean =
        nodeIndex == row.index &&
            selectIndex == row.node.selectIndex &&
            owner == row.owner?.toString() &&
            branched == row.node.branched &&
            messages === row.node.messages
}

internal fun MessageNodeEntity.placed(node: MessageNode): PlacedNode =
    PlacedNode(node, branchOwner?.let { runCatching { Uuid.parse(it) }.getOrNull() }, nodeIndex)

/** Every file name a chat (live or in the bin) or a chat wallpaper points at, in one pass. */
internal suspend fun referencedFileNames(database: AppDatabase): Set<String> = withContext(Dispatchers.IO) {
    val names = HashSet<String>()
    val db = database.openHelper.readableDatabase
    listOf(
        "SELECT messages FROM message_node",
        "SELECT messages FROM chat_bin_node",
        "SELECT conversation_json FROM chat_bin",
        "SELECT wallpaper FROM conversationentity WHERE wallpaper != ''",
    ).forEach { sql -> db.query(sql).use { c -> while (c.moveToNext()) c.getString(0)?.let { collectFileNames(it, names) } } }
    names
}

/** Adds the name of every chat-folder file (upload, images, videos) [text] points at. */
internal fun collectFileNames(text: String, into: MutableSet<String>) {
    FILE_REF.findAll(text).forEach { into += it.groupValues[1] }
}

private val FILE_REF = Regex("""/files/(?:upload|images|videos)/([^"'\\/\s?#)]+)""")

/** Rows to remove, insert and update for one [computeNodeSyncPlan] result, plus the
 *  post-sync encode-skip cache state. */
internal data class NodeSyncPlan(
    val deleteIds: List<String>,
    val insert: List<MessageNodeEntity>,
    val update: List<MessageNodeEntity>,
    val nextCache: Map<String, SyncedNode>,
)

/**
 * 2026-10-03 perf round - pure diff between the persisted message_node rows and the
 * in-memory nodes of a conversation. Node identity is the node id; a node is "changed"
 * when its index, selected variant or encoded messages differ from the persisted row.
 * Top-level + internal so it is unit-testable without Room (see ConversationNodeSyncPlanTest).
 */
internal fun computeNodeSyncPlan(
    conversationId: String,
    existing: List<NodeFingerprint>,
    nodes: List<MessageNode>,
    prevEncoded: Map<String, SyncedNode>? = null,
    contentById: Map<String, String> = emptyMap(),
): NodeSyncPlan {
    val existingById = existing.associateBy { it.id }
    // Every row: the chat as shown and each version's stashed later messages.
    val placed = nodes.flattenBranches()
    val newNodeIds = HashSet<String>(placed.size)
    val inserts = ArrayList<MessageNodeEntity>()
    val updates = ArrayList<MessageNodeEntity>()
    val nextCache = HashMap<String, SyncedNode>(placed.size)
    placed.forEach { row ->
        val node = row.node
        val index = row.index
        val owner = row.owner?.toString()
        val id = node.id.toString()
        newNodeIds += id
        val prior = existingById[id]
        val cached = prevEncoded?.get(id)
        // Identity fast path: the repo fetched no content for this row
        // (cache warm, identity unchanged, exact list instance), so the persisted content
        // is by construction the encoding we already hold - skip without touching it.
        if (prior != null && cached != null && cached.sameRow(row) &&
            prior.messages == null && contentById[id] == null
        ) {
            nextCache[id] = cached
            return@forEach
        }
        // Content path (cold cache / identity mismatch): the node's
        // message list is the exact instance we encoded last sync AND the persisted row
        // still equals that encoding (external writers self-heal through this check).
        val dbContent = prior?.messages ?: contentById[id]
        if (prior != null && cached != null && cached.sameRow(row) &&
            dbContent != null &&
            cached.encoded == dbContent
        ) {
            nextCache[id] = cached
            return@forEach
        }
        val encoded = JsonInstant.encodeToString(node.messages)
        val entity = MessageNodeEntity(
            id = id,
            conversationId = conversationId,
            nodeIndex = index,
            messages = encoded,
            selectIndex = node.selectIndex,
            branchOwner = owner,
            branched = node.branched,
        )
        if (prior == null) {
            inserts += entity
        } else if (prior.nodeIndex != index ||
            prior.selectIndex != node.selectIndex ||
            prior.branchOwner != owner ||
            prior.branched != node.branched ||
            // Unknown content (neither the row nor the fetch carried it) is treated as
            // changed: one redundant rewrite inside the rare cold-cache window beats a
            // silently stale row.
            (dbContent?.let { it != encoded } ?: true)
        ) {
            updates += entity
        }
        nextCache[id] = SyncedNode(index, node.selectIndex, node.messages, encoded, owner, node.branched)
    }
    val deleteIds = existing.asSequence().map { it.id }.filter { it !in newNodeIds }.toList()
    return NodeSyncPlan(deleteIds = deleteIds, insert = inserts, update = updates, nextCache = nextCache)
}

private const val CONVERSATION_REPOSITORY_TAG = "ConversationRepository"

/**
 * Encodes [Conversation.chatModelId] for the `chat_model_id` column. `null` (no override)
 * stores as the empty string, matching the `folder_id` convention.
 */
/** After a restore the keyword index is rebuilt only when it is empty and there are chats to index. */
internal fun needsKeywordReindex(hasRows: Boolean, conversations: Int): Boolean = !hasRows && conversations > 0

/**
 * Phase A full-protocol round - encodes the per-conversation memory override into the
 * `memory_enabled` column: "" = inherit the assistant's enableMemory, "1"/"0" = pinned
 * for this conversation only. Shared by the row mapper and the single-column update so
 * both sides can never drift.
 */
internal fun encodeMemoryEnabled(enabled: Boolean?): String = when (enabled) {
    null -> ""
    true -> "1"
    false -> "0"
}

/** Inverse of [encodeMemoryEnabled]; anything unrecognized means "inherit". */
internal fun decodeMemoryEnabled(stored: String): Boolean? = when (stored) {
    "1" -> true
    "0" -> false
    else -> null
}

internal fun encodeChatModelId(chatModelId: Uuid?): String = chatModelId?.toString() ?: ""
/**
 * Decodes the `chat_model_id` column back to [Conversation.chatModelId]. A blank column means
 * "no override". A malformed stored value must not throw - a corrupt row would otherwise make
 * the conversation unopenable - so it decodes to `null` with a warning naming the bad value.
 */
internal fun decodeChatModelId(stored: String): Uuid? {
    if (stored.isEmpty()) return null
    return try {
        Uuid.parse(stored)
    } catch (e: IllegalArgumentException) {
        // android.util.Log is unmocked in JVM unit tests (throws instead of logging), so this
        // testable top-level function uses the Logging facade instead - see the identical note
        // in GeminiProvider.kt's resolveStreamFailureCause.
        Logging.log(CONVERSATION_REPOSITORY_TAG, "Malformed chat_model_id \"$stored\" in conversation row; treating as unset: ${e.message}")
        null
    }
}

/**
 * audit/rooms (P1) - the `participants` column, a JSON array of assistant ids. Empty = a 1:1
 * conversation, which is what every pre-rooms row and every non-room chat stores.
 */
internal fun encodeParticipants(participants: List<Uuid>): String =
    if (participants.isEmpty()) "[]" else JsonInstant.encodeToString(participants.map { it.toString() })

/**
 * A corrupt participants value must degrade to a plain 1:1 chat rather than make the
 * conversation unopenable. Unknown assistant ids are kept: which of them still exist is a
 * settings question, not a storage one, and dropping them here would silently rewrite the room.
 */
internal fun decodeParticipants(stored: String): List<Uuid> {
    if (stored.isBlank() || stored == "[]") return emptyList()
    val raw = try {
        JsonInstant.decodeFromString<List<String>>(stored)
    } catch (e: IllegalArgumentException) {
        Logging.log(
            CONVERSATION_REPOSITORY_TAG,
            "Malformed participants \"$stored\" in conversation row; treating as 1:1: ${e.message}",
        )
        return emptyList()
    }
    return raw.mapNotNull { value ->
        try {
            Uuid.parse(value)
        } catch (e: IllegalArgumentException) {
            Logging.log(
                CONVERSATION_REPOSITORY_TAG,
                "Malformed participant id \"$value\"; skipped: ${e.message}",
            )
            null
        }
    }
}

/** `room_mode` ⇄ [RoomMode]; an unknown wire value decodes to [RoomMode.NONE]. */
internal fun encodeRoomMode(mode: RoomMode): String = mode.wire

internal fun decodeRoomMode(stored: String): RoomMode = RoomMode.fromWire(stored)

/** `room_host_id`; blank means "the conversation's own assistant is the host". */
internal fun encodeRoomHostId(hostId: Uuid?): String = hostId?.toString() ?: ""

internal fun decodeRoomHostId(stored: String): Uuid? = decodeChatModelId(stored)

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val replyDoneAt: Long = 0,
    val lastReadAt: Long = 0,
    val participants: String = "[]",
    val roomMode: String = "",
    val roomHostId: String = "",
    /** Incognito: the drawer's menu and delete wording depend on it. */
    val isEphemeral: Boolean = false,
)

/** The row as the save path writes it, with the unread marks it does not own carried over. */
internal fun ConversationEntity.keepingReadMarks(
    marks: me.rerere.rikkahub.data.db.dao.ConversationReadMarks?,
): ConversationEntity =
    if (marks == null) this else copy(replyDoneAt = marks.replyDoneAt, lastReadAt = marks.lastReadAt)

/** Why and from whose list a chat he deleted went to "Recently deleted". */
data class ChatBinNote(val reason: ChatBinReason, val assistantName: String)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)

/**
 * Pure grouping/decoding for the batched node read so the
 * ordering, favorite marking and per-row corruption policy are unit-testable without a
 * database: rows keep DB order per conversation, favorites come from the prefetched set,
 * and an undecodable row is dropped on its own instead of failing the batch.
 */
internal fun buildMessageNodesByConversation(
    entities: List<MessageNodeEntity>,
    favoriteNodeIds: Set<Uuid>,
    onDropped: (nodeId: String, failure: Throwable) -> Unit = { _, _ -> },
): Map<String, List<MessageNode>> {
    val byConversation = linkedMapOf<String, MutableList<PlacedNode>>()
    entities.forEach { entity ->
        val nodeId = runCatching { Uuid.parse(entity.id) }.getOrNull() ?: return@forEach
        val messages = runCatching {
            JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        }.getOrElse { failure ->
            onDropped(entity.id, failure)
            return@forEach
        }
        val node = MessageNode(
            id = nodeId,
            messages = messages,
            selectIndex = entity.selectIndex,
            branched = entity.branched,
            isFavorite = nodeId in favoriteNodeIds,
        )
        byConversation.getOrPut(entity.conversationId) { mutableListOf() } += entity.placed(node)
    }
    // Stashed versions ride along under the node they belong to.
    return byConversation.mapValuesTo(LinkedHashMap()) { (_, rows) ->
        if (rows.all { it.owner == null }) rows.map { it.node } else rebuildBranches(rows)
    }
}

/**
 * Rows in other tables that name [conversationId] with no foreign key, removed or unlinked with it
 * (run inside the delete's transaction, so a failed delete cannot leave a half-erased chat).
 */
internal suspend fun purgeConversationLinks(database: AppDatabase, conversationId: String, keepRoomBoard: Boolean = false) {
    // A deleted chat left its content behind: research reports
    // (question + full markdown) stayed in the research history, video prompts and their files
    // stayed listed, parked cron approvals kept the tool args, and saved artifacts kept the
    // document body - all of which the NEXT backup archived and a restore brought back.
    database.researchRunDao().deleteForConversation(conversationId)
    database.videoGenTaskDao().deleteForConversation(conversationId)
    database.artifactDao().deleteForConversation(conversationId)
    database.cronApprovalDao().deleteForConversation(conversationId)
    // The room's work board (task text and results) and the Telegram chat binding go too; a
    // binding left behind sent the chat's next message into a conversation that is gone. A room
    // in "Recently deleted" keeps its board until its entry goes ([keepRoomBoard]).
    if (!keepRoomBoard) {
        database.roomTaskDao().deleteForConversation(conversationId)
        database.roomClaimDao().deleteForConversation(conversationId)
    }
    database.telegramChatDao().deleteForConversation(conversationId)
    // Cron run history and Study projects keep their rows (the health line and the daily run cap
    // count the runs) and lose the link.
    database.scheduledJobRunDao().clearConversation(conversationId)
    database.herStudyDao().clearConversation(conversationId)
    // Memories extracted from this chat are DELIBERATELY kept (a fact is
    // meant to outlive the conversation it came from; EPHEMERAL_SCRUB_TARGETS already treats the
    // column as conversation-referencing, and incognito chats are excluded from extraction). What
    // must not survive is a provenance pointer naming a row that no longer exists, so clear it on
    // both the row and its revision ledger.
    database.memoryDao().clearSourceConversation(conversationId)
    database.memoryDao().clearRevisionSourceConversation(conversationId)
    // v63 - the same for memory evidence and mined say-do events (the rows stay, the link goes).
    database.beliefDao().clearEvidenceConversation(conversationId)
    database.behaviorDao().clearConversation(conversationId)
    // v65 - paid media calls stay counted against the day's cap, without the chat: an incognito
    // chat's calls would otherwise keep its id into every archive once the chat is gone.
    database.mediaLedgerDao().clearConversation(conversationId)
}

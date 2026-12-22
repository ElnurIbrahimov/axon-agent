package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.files.FileFolders
import android.content.Context
import android.util.Log
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.movedToAssistant
import me.rerere.rikkahub.data.model.rebuildBranches
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.placed
import me.rerere.rikkahub.data.repository.rehomeRestoredChat
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

private const val TAG = "BackupBrowser"

/**
 * Reads a backup archive without applying it: lists conversations and assistants, and can
 * merge selected items into the live database. Nothing here replaces existing rows - the
 * full restore path stays the only overwrite mechanism.
 *
 * The archive's database is staged into the cache directory, reconciled for upstream
 * archives, opened read-only-ish through a throwaway Room instance and deleted afterwards.
 */
class BackupBrowser(
    private val context: Context,
    private val json: Json,
    private val database: AppDatabase,
    private val conversationRepository: ConversationRepository,
    private val settingsStore: SettingsStore,
    /** Room to unpack into a folder; the phone's own count unless a test passes one. */
    private val freeSpace: ((File) -> Long)? = null,
    /** How long a merge waits for the stored settings before it gives up without touching a chat. */
    private val settingsWaitMs: Long = 10_000L,
) {

    data class ConversationItem(
        val id: String,
        val title: String,
        val assistantId: String,
        val updateAt: Long,
        val messageCount: Int,
        val exists: Boolean,
        /** Locked now or when the archive was made: its title shows only while locked chats are unlocked. */
        val locked: Boolean = false,
    )

    data class AssistantItem(
        val id: String,
        val name: String,
        val exists: Boolean,
    )

    data class ArchiveInfo(
        val createdAtEpochMs: Long,
        val hasDatabase: Boolean,
        val manifest: BackupManifest?,
        val conversations: List<ConversationItem>,
        val assistants: List<AssistantItem>,
    )

    data class ConversationImportSummary(
        val imported: Int,
        val skipped: Int,
        val failed: Int,
    )

    /**
     * [trustedCopy]: the archive holds his own database that was set aside as damaged
     * (CorruptDatabaseQuarantine.salvageArchive); it is read as far as it reads instead of refused.
     */
    suspend fun inspect(archive: File, trustedCopy: Boolean = false): ArchiveInfo = withContext(Dispatchers.IO) {
        val manifest = readManifest(archive)
        val assistantItems = readAssistants(archive)
            .map { (id, name) ->
                AssistantItem(
                    id = id,
                    name = name,
                    exists = settingsStore.settingsFlow.value.assistants.any { it.id.toString() == id },
                )
            }
        val hasDatabase = archiveHasDatabase(archive)

        val conversations: List<ConversationItem> = when {
            manifest?.conversations?.isNotEmpty() == true -> manifest.conversations.map { ref ->
                ConversationItem(
                    id = ref.id,
                    title = ref.title,
                    assistantId = ref.assistantId,
                    updateAt = ref.updateAt,
                    messageCount = ref.messageCount,
                    exists = database.conversationDao().getConversationById(ref.id) != null,
                )
            }

            hasDatabase -> withStagedDatabase(archive, trustedCopy) { staged, _ ->
                val counts = mutableMapOf<String, Int>()
                // Best-effort: one damaged message page in a set-aside copy must not hide every chat.
                runCatching { countMessagesInto(staged, counts) }.onFailure { Log.w(TAG, "message counts could not be read", it) }
                staged.conversationDao().getAll().first().map { entity ->
                    ConversationItem(
                        id = entity.id,
                        title = entity.title,
                        assistantId = entity.assistantId,
                        updateAt = entity.updateAt,
                        messageCount = counts[entity.id] ?: 0,
                        exists = database.conversationDao().getConversationById(entity.id) != null,
                    )
                }
            }

            else -> emptyList()
        }

        // A lock list that could not be read counts every chat as locked.
        val liveLocked = if (LockedChats.awaitLoaded()) LockedChats.ids.value else null
        val archivedLocked = readArchivedLocks(archive)
        ArchiveInfo(
            createdAtEpochMs = manifest?.createdAtEpochMs?.takeIf { it > 0L } ?: archive.lastModified(),
            hasDatabase = hasDatabase,
            manifest = manifest,
            conversations = conversations
                .map { it.copy(locked = browserLocked(it.id, liveLocked, archivedLocked)) }
                .sortedByDescending { it.updateAt },
            assistants = assistantItems,
        )
    }

    /** The chats the archive's own settings had locked. */
    private fun readArchivedLocks(archive: File): Set<String> = runCatching {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry("settings.json") ?: return@use emptySet()
            val text = readZipEntryBounded(zip, entry, BACKUP_MAX_JSON_BYTES)?.decodeToString() ?: return@use emptySet()
            json.parseToJsonElement(text).jsonObject["lockedChatIds"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet() ?: emptySet()
        }
    }.getOrElse {
        Log.w(TAG, "Could not read the archive's locked chats; only the current ones stay hidden", it)
        emptySet()
    }

    private val chatService: me.rerere.rikkahub.service.ChatService by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get()
    }

    /**
     * One chat of a merge, written into the live database. One he deleted earlier in this
     * process is no longer treated as deleted, or it would drop everything he sends there.
     */
    internal suspend fun writeBack(conversation: Conversation) {
        conversationRepository.insertConversation(conversation)
        chatService.chatWrittenBack(conversation.id)
    }

    /**
     * Merges the selected conversations (with all their message nodes) into the live
     * database. Existing rows are never touched: an id that already exists is skipped.
     * Each lands where the sidebar shows it ([homeFor]), so assistants merged along with them
     * go first. Returns per-outcome counts.
     */
    suspend fun importConversations(
        archive: File,
        ids: Set<String>,
        trustedCopy: Boolean = false,
        /** The set-aside folder [archive] was made from; its notice is the one a merge may end. */
        setAsideFolder: String = "",
    ): ConversationImportSummary = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext ConversationImportSummary(0, 0, 0)
        val (imported, skipped, failed) = withStagedDatabase(archive, trustedCopy) { staged, _ ->
            mergeConversations(staged, archive, ids)
        }
        // The damaged-database notice is his way back to the set-aside copy: it ends only when
        // a merge from that copy brought chats back and none failed, and only while it still
        // names that copy (a newer damage's notice stays).
        if (trustedCopy && CorruptDatabaseQuarantine.mergeEndsNotice(imported, failed)) {
            CorruptDatabaseQuarantine.clearNoticeIfFor(context, setAsideFolder)
        }
        ConversationImportSummary(imported, skipped, failed)
    }

    /** The merge of [ids] from [staged], the opened database of [archive], into the live one. */
    internal suspend fun mergeConversations(staged: AppDatabase, archive: File, ids: Set<String>): ConversationImportSummary {
        val existing = ids.filter { database.conversationDao().getConversationById(it) != null }.toSet()
        if (existing.size == ids.size) return ConversationImportSummary(0, existing.size, 0)
        val settings = storedSettings()
        val archivedLocks = readArchivedLocks(archive)
        var imported = 0
        var failed = 0
        for (id in ids - existing) {
            runCatching {
                val entity = staged.conversationDao().getConversationById(id)
                    ?: error("Conversation $id not found in backup")
                val nodes = nodesFromRows(
                    staged.messageNodeDao().getNodesOfConversation(id),
                    // Best-effort: other versions that cannot be read must not cost the chat itself.
                    runCatching { staged.messageNodeDao().getStashedNodesOfConversationPaged(id, Int.MAX_VALUE, 0) }
                        .onFailure { Log.w(TAG, "stashed versions of $id could not be read", it) }
                        .getOrDefault(emptyList()),
                    ::toDomainNode,
                )
                val chat = homeFor(staged, conversationRepository.conversationEntityToConversation(entity, nodes), settings)
                // Before its row: a chat locked in the archive must not show in a list for a moment,
                // and one that cannot be locked does not come at all.
                if (id in archivedLocks) lock(id)
                writeBack(chat)
                copyConversationSides(staged, archive, id, nodes)
            }.onSuccess {
                imported++
            }.onFailure {
                failed++
                Log.w(TAG, "Import of conversation $id failed", it)
            }
        }
        return ConversationImportSummary(imported, existing.size, failed)
    }

    /**
     * The settings as stored, never the placeholder that stands in while they cannot be read: it
     * knows none of his assistants, so every chat would be moved to another one.
     */
    private suspend fun storedSettings(): Settings =
        withTimeoutOrNull(settingsWaitMs) { settingsStore.settingsFlowRaw.first { !it.init } }
            ?: error("The app's settings cannot be read right now. Try again in a moment.")

    private suspend fun lock(id: String) {
        LockedChats.add(id)
        settingsStore.update { if (id in it.lockedChatIds) it else it.copy(lockedChatIds = it.lockedChatIds + id) }
    }

    /**
     * [chat] where the sidebar shows it: its folder comes along when its assistant is here, else it
     * lands unfiled; a missing assistant or room member is replaced as for a chat from "Recently
     * deleted" ([rehomeRestoredChat]). A chat that changes assistants leaves the old one's context
     * blocks behind.
     */
    private suspend fun homeFor(staged: AppDatabase, chat: Conversation, settings: Settings): Conversation {
        val assistants = settings.assistants.mapTo(HashSet()) { it.id }
        val folder = chat.folderId?.takeIf { chat.assistantId in assistants && bringFolder(staged, it, chat.assistantId) }
        val home = rehomeRestoredChat(chat, assistants, settings.getCurrentAssistant().id, setOfNotNull(folder))
        return if (home.assistantId == chat.assistantId) home else home.movedToAssistant(home.assistantId)
    }

    /**
     * True once [folder] of [assistant] is here, copied from [staged] when it was not. A folder that
     * cannot be read or written costs the chat its folder, never the chat.
     */
    private suspend fun bringFolder(staged: AppDatabase, folder: Uuid, assistant: Uuid): Boolean = try {
        val id = folder.toString()
        val row = database.folderDao().getFolderById(id)
            ?: staged.folderDao().getFolderById(id)
                ?.takeIf { it.assistantId == assistant.toString() }
                ?.also { database.folderDao().insert(it) }
        row?.assistantId == assistant.toString()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "folder $folder could not be brought along; its chat lands unfiled", e)
        false
    }

    /**
     * The merge import used to copy only the conversation + its nodes: every
     * starred message and the compaction row of the imported chats were dropped (the
     * full-archive restore only carried them because it copies the whole database).
     * Best-effort per item - a copy failure must not fail the conversation import.
     */
    private suspend fun copyConversationSides(
        staged: AppDatabase,
        archive: File,
        conversationId: String,
        nodes: List<MessageNode>,
    ) {
        // The merge used to copy the conversation and its nodes only:
        // the merged chat reported success and then showed broken images, an empty artifact
        // gallery and no research history, because none of the side tables or files came along.
        copyAttachmentsAndArtifacts(staged, archive, conversationId, nodes)
        copyFavoritesAndCompaction(staged, conversationId)
        // Two more conversation-owned tables. Their rows are what the
        // chat cards render, so a merged conversation used to show a research card that opened
        // nothing and a video task that no longer existed:
        //   - ResearchRunEntity (question + full reportMd + sources)
        //   - VideoGenTaskEntity (prompt + status + output path)
        // The other conversation-REFERENCING tables deliberately stay behind, because they are
        // not owned by the conversation: telegram_chats is a chat->conversation pointer (it
        // self-heals), cron_approvals is a transient parking row, scheduled_job_runs belongs to
        // the job, her_project is the Study project (the column is its last-session pointer),
        // and message_embeddings is a derived cache.
        copyResearchRuns(staged, conversationId)
        copyVideoTasks(staged, archive, conversationId)
        copyRoomBoard(staged, conversationId)
    }

    /** A room's task board and claims list (an older archive may have neither table). */
    private suspend fun copyRoomBoard(staged: AppDatabase, conversationId: String) {
        runCatching {
            staged.roomTaskDao().boardOnce(conversationId).forEach { database.roomTaskDao().upsert(it) }
        }.onFailure { Log.w(TAG, "room task copy failed for $conversationId", it) }
        runCatching {
            staged.roomClaimDao().claimsOnce(conversationId).forEach { row ->
                runCatching { database.roomClaimDao().insert(row) }
                    .onFailure { Log.w(TAG, "room claim ${row.id} not copied for $conversationId", it) }
            }
        }.onFailure { Log.w(TAG, "room claim copy failed for $conversationId", it) }
    }

    /** The conversation's research reports, by primary key. */
    private suspend fun copyResearchRuns(staged: AppDatabase, conversationId: String) {
        runCatching {
            val rows = staged.researchRunDao().forConversation(conversationId)
            if (rows.isNotEmpty()) database.researchRunDao().insertAll(rows)
            Log.i(TAG, "copyResearchRuns: ${rows.size} row(s) for $conversationId")
        }.onFailure { Log.w(TAG, "research run copy failed for $conversationId", it) }
    }

    /** The conversation's video tasks, plus their rendered file when the
     *  archive carries it (video outputs have no node reference, so the attachment sweep above
     *  cannot find them). */
    private suspend fun copyVideoTasks(staged: AppDatabase, archive: File, conversationId: String) {
        runCatching {
            val rows = staged.videoGenTaskDao().forConversation(conversationId)
            if (rows.isEmpty()) return@runCatching
            database.videoGenTaskDao().insertAll(rows)
            val names = rows.mapNotNull { it.localPath?.substringAfterLast('/')?.takeIf(String::isNotBlank) }
            if (names.isEmpty()) return@runCatching
            ZipFile(archive).use { zip ->
                for (name in names) {
                    val entry = zip.getEntry("${FileFolders.VIDEOS}/$name") ?: continue
                    val destination = File(File(context.filesDir, FileFolders.VIDEOS), name)
                    if (destination.exists()) continue
                    destination.parentFile?.mkdirs()
                    copyEntryCapped(zip, entry, destination)
                }
            }
        }.onFailure { Log.w(TAG, "video task copy failed for $conversationId", it) }
    }

    private suspend fun copyAttachmentsAndArtifacts(
        staged: AppDatabase,
        archive: File,
        conversationId: String,
        nodes: List<MessageNode>,
    ) {
        // Artifacts: the archive's rows for THIS conversation, restored by primary key so a
        // revision chain keeps its parent links.
        runCatching {
            val rows = staged.artifactDao().listForConversation(conversationId, 1_000).first()
            if (rows.isNotEmpty()) database.artifactDao().upsertAll(rows)
        }.onFailure { Log.w(TAG, "artifact copy failed for $conversationId", it) }

        // Files: the archive carries upload/ images/ videos/ entries as flat names; the message
        // parts reference them by URI, so a name that appears anywhere in this conversation's
        // nodes is a file it needs.
        runCatching {
            val haystack = nodes.joinToString("|")
            // The same ceilings as a full restore: an attachment copy had none, so a crafted
            // archive could fill the disk through one browsed chat.
            var entries = 0
            var totalBytes = 0L
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) {
                    entries++
                    backupArchiveLimitViolation(entries, 0, totalBytes)?.let { error(it) }
                    if (entry.isDirectory) continue
                    val folder = entry.name.substringBefore('/')
                    if (folder !in listOf(FileFolders.UPLOAD, FileFolders.IMAGES, FileFolders.VIDEOS, FileFolders.TOOL_OUTPUTS)) continue
                    if ('/' !in entry.name) continue
                    val relative = entry.name.substringAfter('/')
                    if (relative.isBlank() || '/' in relative || ".." in relative) continue
                    if (!attachmentIsReferenced(haystack, relative)) continue
                    val destination = File(File(context.filesDir, folder), relative)
                    if (destination.exists()) continue
                    destination.parentFile?.mkdirs()
                    totalBytes += copyEntryCapped(zip, entry, destination)
                }
            }
        }.onFailure { Log.w(TAG, "attachment copy failed for $conversationId", it) }
    }

    private suspend fun copyFavoritesAndCompaction(staged: AppDatabase, conversationId: String) {
        runCatching {
            // Node ids and the conversation id survive the import, so the ref key
            // ("node:<conversationId>:<nodeId>") stays valid on the live side.
            staged.favoriteDao().getFavoriteNodeIdsOfConversation(conversationId).forEach { nodeId ->
                val favorite = staged.favoriteDao().getByRefKey("node:$conversationId:$nodeId")
                if (favorite != null) database.favoriteDao().upsert(favorite)
            }
        }.onFailure { Log.w(TAG, "favorite copy failed for $conversationId", it) }
        runCatching {
            staged.conversationCompactionDao().getByConversationId(conversationId)?.let { row ->
                database.conversationCompactionDao().upsert(row)
            }
        }.onFailure { Log.w(TAG, "compaction copy failed for $conversationId", it) }
    }

    /** Merges selected assistants from the archive's settings.json into live settings. */
    suspend fun importAssistants(archive: File, ids: Set<String>): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        val elements = readAssistantElements(archive)
        val current = settingsStore.settingsFlow.value
        val present = current.assistants.map { it.id.toString() }.toSet()
        val missing = ids - present
        fun decoded(id: String): Assistant? = elements[id]?.let { element ->
            // The archive's settings.json is credential-free: a masked header value has no live
            // counterpart for an assistant that does not exist here, so it becomes blank instead
            // of being sent as the literal mask.
            runCatching { json.decodeFromJsonElement<Assistant>(mergeLiveCredentials(element, null)) }
                .onFailure { Log.w(TAG, "Assistant $id decode failed", it) }
                .getOrNull()
        }
        val chosen = missing.mapNotNull { decoded(it) }
        // Its crew comes along: a seat runs as its crew member, and without it the seat would
        // point at nobody. (An archive from before crews links nothing; the next read converts it.)
        val crew = chosen.flatMap { lead -> lead.subAgents.mapNotNull { it.linkedAssistantId?.toString() } }
            .distinct()
            .filter { it !in present && it !in missing }
            .mapNotNull { decoded(it) }
        val additions = chosen + crew
        if (additions.isNotEmpty()) {
            settingsStore.update { settings ->
                settings.copy(assistants = settings.assistants + additions)
            }
        }
        additions.size
    }

    private fun toDomainNode(entity: MessageNodeEntity): MessageNode {
        val messages = JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        return MessageNode(
            id = Uuid.parse(entity.id),
            messages = messages,
            selectIndex = entity.selectIndex,
            branched = entity.branched,
            isFavorite = false,
        )
    }

    private fun readManifest(archive: File): BackupManifest? = runCatching {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry(BACKUP_MANIFEST_ENTRY) ?: return@use null
            // Bounded read on the decompressed stream, not the declared size.
            val bytes = readZipEntryBounded(zip, entry, BACKUP_MAX_JSON_BYTES) ?: return@use null
            decodeBackupManifest(json, bytes)
        }
    }.getOrNull()

    private fun readAssistants(archive: File): List<Pair<String, String>> = runCatching {
        readAssistantElements(archive)
            // Crew members are not picked here: they come along with their lead (importAssistants).
            .filterValues { element -> !isCrewMemberElement(element) }
            .map { (id, element) -> id to (element["name"]?.jsonPrimitive?.contentOrNull ?: "") }
    }.getOrDefault(emptyList())

    private fun isCrewMemberElement(element: JsonObject): Boolean =
        (element["tags"] as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == CREW_MEMBERS_TAG_ID.toString() } == true

    private fun readAssistantElements(archive: File): Map<String, JsonObject> = runCatching {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry("settings.json") ?: return@use emptyMap()
            val text = readZipEntryBounded(zip, entry, BACKUP_MAX_JSON_BYTES)
                ?.decodeToString() ?: return@use emptyMap()
            val assistants = json.parseToJsonElement(text).jsonObject["assistants"]?.jsonArray
                ?: return@use emptyMap()
            buildMap {
                for (element in assistants) {
                    val obj = element.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                    put(id, obj)
                }
            }
        }
    }.getOrElse {
        Log.w(TAG, "Could not read assistants from the archive", it)
        emptyMap()
    }

    private fun archiveHasDatabase(archive: File): Boolean = runCatching {
        ZipFile(archive).use { zip -> zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) != null }
    }.getOrDefault(false)

    /**
     * Extracts the archive database to a cache staging directory, reconciles it for
     * opening (upstream archives lack fork tables/schema version), opens a throwaway
     * Room instance and hands it to [block]. Everything is deleted afterwards.
     *
     * A [trustedCopy] (his own set-aside database, known damaged) skips the integrity gate and the
     * reconcile, which open it through the framework's handler that deletes a corrupt file; its
     * search index is dropped and it is opened so that further damage never closes it.
     */
    private suspend fun <T> withStagedDatabase(
        archive: File,
        trustedCopy: Boolean = false,
        block: suspend (AppDatabase, File) -> T,
    ): T = withContext(Dispatchers.IO) {
        val staging = Files.createTempDirectory(context.cacheDir.toPath(), "backup-browse-").toFile()
        try {
            val target = File(staging, DatabaseBackup.ARCHIVE_DATABASE)
            // Beside the database under its name, or SQLite never reads the archive's newest commits.
            val wal = File(target.path + "-wal")
            var found = false
            var iteratedEntries = 0
            var totalBytes = 0L
            val limits = BackupSizeLimits.forFreeSpace(freeSpace?.invoke(staging) ?: allocatableBytesOf(context, staging))
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) {
                    iteratedEntries++
                    val destination = when (entry.name) {
                        DatabaseBackup.ARCHIVE_DATABASE -> target
                        DatabaseBackup.WAL -> wal
                        else -> null
                    }
                    // A big backup opened on a nearly full phone used to unpack until the disk was
                    // full. Only what is unpacked here counts against the room: its photos, videos
                    // and workspace files stay in the archive.
                    backupArchiveLimitViolation(
                        iteratedEntries, entry.size, totalBytes, limits,
                        writtenBytes = totalBytes + if (destination != null) entry.size.coerceAtLeast(0) else 0L,
                    )?.let { message ->
                        throw IllegalArgumentException(message)
                    }
                    if (destination == null) continue
                    if (destination == target) found = true
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(destination).use { output ->
                            // Count actual decompressed bytes, within the room left as well.
                            val (cap, overCap) = limits.nextEntryCap(totalBytes)
                            totalBytes += input.copyToWithLimit(output = output, maxBytes = cap) { overCap }
                        }
                    }
                }
            }
            require(found) { "This backup has no chat database." }
            if (!trustedCopy) {
                // Same probe order as BackupManager.stageRestore: a legacy
                // archive can carry its newest commits in the staged `-wal` sidecar, so merge it
                // BEFORE probing - the probe must judge the bytes the app will actually open.
                mergeStagedWalForProbe(target)
                // Security round - integrity first: refuse a crafted database before normalize/
                // reconcile/Room open it.
                require(backupDatabaseIntegrityOk(target)) {
                    "The backup database failed its integrity check."
                }
            }
            // An archive written by a NEWER build carries columns this
            // one cannot know about. The reconciler leaves such a file untouched, and Room then
            // fails with "Room cannot verify the data integrity", which reads like corruption.
            // Refuse it up front and say what is actually wrong.
            val archiveSchema = sqliteUserVersionOf(target)
            require(archiveSchema <= ImportedDatabaseReconciler.EXPECTED_VERSION) {
                "This backup was written by a newer version of the app (schema v$archiveSchema, " +
                    "this build understands v${ImportedDatabaseReconciler.EXPECTED_VERSION}). " +
                    "Update the app, then restore it."
            }
            if (trustedCopy) {
                dropSearchIndex(target)
                // Merges the WAL when it can; its integrity check is expected to fail on this copy.
                runCatching { DatabaseBackup.normalize(context, target) }
                    .onFailure { Log.w(TAG, "the set-aside copy did not normalize; reading it as it is", it) }
            } else {
                DatabaseBackup.normalize(context, target)
                ImportedDatabaseReconciler.reconcileDatabaseFile(target)
            }
            val room = AppDatabaseFactory.create(context, target.absolutePath, keepOpenOnCorruption = trustedCopy)
            try {
                block(room, target)
            } finally {
                room.close()
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /** A damaged index is the likeliest hurt in a set-aside copy, and reading chats never needs it. */
    private fun dropSearchIndex(databaseFile: File) {
        runCatching { dropMessageFts(databaseFile) }.onFailure { Log.w(TAG, "could not drop the set-aside copy's search index", it) }
    }

    private fun dropMessageFts(databaseFile: File) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        // Our own handler: requery's default one DELETES a file it finds corrupt.
        SQLiteDatabase.openDatabase(configuration, null) { error("corrupt") }.use { db ->
            db.execSQL("DROP TABLE IF EXISTS message_fts")
        }
    }

    /** Fills [counts] with each chat's message rows; a failure part way keeps what was read. */
    private fun countMessagesInto(staged: AppDatabase, counts: MutableMap<String, Int>) {
        staged.openHelper.readableDatabase.query(
            "SELECT conversation_id, COUNT(*) FROM message_node GROUP BY conversation_id"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                counts[cursor.getString(0)] = cursor.getInt(1)
            }
        }
    }
}

/**
 * A merged chat's nodes as the live loader builds them: the shown rows, with each stashed
 * version's later messages put back under the node it belongs to (so no other version is lost).
 * A stashed row that does not decode is left out on its own.
 */
internal fun nodesFromRows(
    shown: List<MessageNodeEntity>,
    stashed: List<MessageNodeEntity>,
    decode: (MessageNodeEntity) -> MessageNode,
): List<MessageNode> {
    val versions = stashed.mapNotNull { row ->
        runCatching { row.placed(decode(row)) }
            .onFailure { Log.w(TAG, "stashed node ${row.id} does not decode; left out", it) }
            .getOrNull()
    }
    return if (versions.isEmpty()) shown.map(decode) else rebuildBranches(shown.map { it.placed(decode(it)) } + versions)
}

/**
 * An archive attachment belongs to a merged conversation only when
 * its file name appears in that conversation's nodes (parts reference files by URI). Pure so the
 * merge's selection rule is testable without a zip or a database.
 */
internal fun attachmentIsReferenced(nodesJson: String, fileName: String): Boolean =
    fileName.isNotBlank() && fileName in nodesJson

/**
 * `PRAGMA user_version` straight out of the SQLite header (offset 60,
 * four bytes big-endian), so an archive can be judged before Room opens it. Returns 0 for a file
 * too short to carry a header, matching SQLite's own treatment of a new database.
 */
internal fun sqliteUserVersion(header: ByteArray): Int {
    if (header.size < 64) return 0
    return ((header[60].toInt() and 0xFF) shl 24) or
        ((header[61].toInt() and 0xFF) shl 16) or
        ((header[62].toInt() and 0xFF) shl 8) or
        (header[63].toInt() and 0xFF)
}

/** Reads only the 64-byte header, never the whole archive. */
private fun sqliteUserVersionOf(file: File): Int = java.io.RandomAccessFile(file, "r").use { raf ->
    val header = ByteArray(64)
    if (raf.read(header) < 64) 0 else sqliteUserVersion(header)
}

/**
 * One archive entry into [destination], at most [BACKUP_MAX_ENTRY_BYTES] (a full restore's
 * ceiling); a cut-off copy is deleted. Returns the bytes written.
 */
private fun copyEntryCapped(zip: ZipFile, entry: java.util.zip.ZipEntry, destination: File): Long = try {
    zip.getInputStream(entry).use { input ->
        FileOutputStream(destination).use { output ->
            input.copyToWithLimit(output = output, maxBytes = BACKUP_MAX_ENTRY_BYTES) { "Backup entry is too large" }
        }
    }
} catch (e: Exception) {
    destination.delete()
    throw e
}

/**
 * Whether the browser treats [id] as a locked chat: locked now ([liveLocked]; null when that list
 * could not be read, and then every chat is), or locked when the archive was made ([archivedLocked]).
 */
internal fun browserLocked(id: String, liveLocked: Set<String>?, archivedLocked: Set<String>): Boolean =
    liveLocked == null || id in liveLocked || id in archivedLocked

/** The title the browser shows and searches for [item], or null while it is locked and locked chats are not open. */
internal fun browsableTitle(item: BackupBrowser.ConversationItem, unlocked: Boolean): String? =
    if (item.locked && !unlocked) null else item.title

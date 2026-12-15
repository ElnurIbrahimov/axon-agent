package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import io.requery.android.database.DatabaseErrorHandler
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import java.io.File

internal object DatabaseBackup {
    const val ARCHIVE_DATABASE = "rikka_hub.db"
    const val WAL = "rikka_hub-wal"
    const val SHM = "rikka_hub-shm"

    /**
     * VACUUM INTO includes committed WAL contents in a consistent, standalone snapshot. For a
     * database in a file the copy runs on a read-only connection of its own ([vacuumOnOwnConnection]):
     * on [database]'s connection it held the app's one writer for the whole copy, so every chat
     * save, Telegram turn and cron run waited on it (and a restore's write gate would wait forever).
     * VACUUM INTO needs only a read on the source, so app writes go on meanwhile.
     */
    fun createSnapshot(
        database: SupportSQLiteDatabase,
        destination: File,
        vacuumOnOwnConnection: (source: String, destination: File) -> Unit = ::vacuumReadOnly,
    ) {
        check(!destination.exists()) { "Backup snapshot already exists" }
        val source = database.path?.takeIf { it != IN_MEMORY && File(it).isFile }
        if (source != null) {
            vacuumOnOwnConnection(source, destination)
        } else {
            database.execSQL("VACUUM main INTO ?", arrayOf(destination.absolutePath))
        }
    }

    /**
     * The copy on its own read-only connection to the LIVE file, opened with [KEEP_LIVE_DATABASE]:
     * requery's default handler deletes a database it finds damaged, and VACUUM INTO reads every
     * page. VACUUM INTO never runs the search index's tokenizer (virtual tables are copied as
     * schema rows). [open] is requery's openDatabase; a test passes its own.
     */
    internal fun vacuumReadOnly(
        source: String,
        destination: File,
        open: (path: String, flags: Int, onCorruption: DatabaseErrorHandler) -> SQLiteDatabase =
            { path, flags, onCorruption -> SQLiteDatabase.openDatabase(path, null, flags, onCorruption) },
    ) {
        vacuumExplainingDamage(destination) {
            open(source, SQLiteDatabase.OPEN_READONLY, KEEP_LIVE_DATABASE).use { connection ->
                connection.execSQL("VACUUM main INTO ?", arrayOf<Any>(destination.absolutePath))
            }
        }
    }

    /** What the live database's own connections do on damage: say so, and nothing else (no delete, no set-aside). */
    internal val KEEP_LIVE_DATABASE = DatabaseErrorHandler { database -> onLiveDatabaseDamage(database?.path) }

    internal fun onLiveDatabaseDamage(path: String?) {
        Log.e("DatabaseBackup", "SQLite reports damage in ${path ?: "the live database"} while it is copied for a backup; the file stays where it is")
    }

    /**
     * Runs [vacuum]; damage it runs into fails the backup with [DAMAGED_LIVE_DATABASE], and a
     * half-written copy is removed. The live file is never touched.
     */
    internal fun vacuumExplainingDamage(destination: File, vacuum: () -> Unit) {
        try {
            vacuum()
        } catch (e: SQLiteDatabaseCorruptException) {
            destination.delete()
            throw IllegalStateException(DAMAGED_LIVE_DATABASE, e)
        }
    }

    internal const val DAMAGED_LIVE_DATABASE =
        "SQLite reports damage in the chat database, so this backup could not copy it. " +
            "Nothing was deleted, and your earlier backups are untouched."

    private const val IN_MEMORY = ":memory:"

    /**
     * Every table/column that can carry data derived from a conversation. The archive scrub
     * deletes rows whose conversation reference points at an ephemeral (incognito) row, so
     * incognito content cannot ride into a backup through a side table - artifacts, research
     * reports, video jobs, memory provenance, run history, Telegram mappings, commitments.
     *
     * This list is DATA and is enforced by
     * [EphemeralScrubCoverageTest], which parses the committed Room schema: every
     * conversation-referencing column must be listed and every listed table/column must
     * exist. The previous hand-written DELETE targeted `message_embeddings`, a table that
     * does not exist (the real table is `MessageEmbeddingEntity`), so the whole strip threw
     * on its first statement and the swallowed `runCatching` in BackupManager left every
     * archive unscrubbed.
     */
    internal data class EphemeralScrubTarget(val table: String, val column: String)

    internal val EPHEMERAL_SCRUB_TARGETS: List<EphemeralScrubTarget> = listOf(
        EphemeralScrubTarget("MessageEmbeddingEntity", "conversation_id"),
        EphemeralScrubTarget("message_node", "conversation_id"),
        EphemeralScrubTarget("conversation_compaction", "conversation_id"),
        EphemeralScrubTarget("artifacts", "conversation_id"),
        EphemeralScrubTarget("ResearchRunEntity", "conversationId"),
        EphemeralScrubTarget("her_project", "conversation_id"),
        EphemeralScrubTarget("VideoGenTaskEntity", "conversationId"),
        EphemeralScrubTarget("cron_approvals", "conversationId"),
        EphemeralScrubTarget("scheduled_job_runs", "conversationId"),
        EphemeralScrubTarget("telegram_chats", "conversationId"),
        EphemeralScrubTarget("MemoryEntity", "source_conversation_id"),
        EphemeralScrubTarget("memory_revision", "source_conversation_id"),
        EphemeralScrubTarget("commitment", "source_conversation_id"),
        // A room's board is conversation-scoped work, with titles and
        // results written by the members. EphemeralScrubCoverageTest caught its absence: without
        // this line an incognito room would have backed up the very task text it was hiding.
        EphemeralScrubTarget("room_tasks", "conversation_id"),
        // v62 - the room's claims list holds what members claimed and disputed; an incognito
        // room's claims stay out of the archive like its board.
        EphemeralScrubTarget("room_claims", "conversation_id"),
        // v57 - the cost ledger books calls made for a chat (its title, memory, summary) under the
        // chat's id; an incognito chat's rows stay out of the archive. Caught by the same test.
        EphemeralScrubTarget("background_usage", "conversation_id"),
        // v60 - "Recently deleted" keeps a deleted memory's source chat; one that came from an
        // incognito chat stays out of the archive like the live memory row would.
        EphemeralScrubTarget("memory_trash", "source_conversation_id"),
        // v63 - memory evidence and mined say-do events keep the chat they came from.
        EphemeralScrubTarget("memory_evidence", "source_conversation_id"),
        EphemeralScrubTarget("behavior_event", "source_conversation_id"),
        // v64 - "Recently deleted" chats. Incognito chats are never binned, so these match no
        // row; they are listed so the coverage test sees every conversation column.
        EphemeralScrubTarget("chat_bin", "conversation_id"),
        EphemeralScrubTarget("chat_bin_node", "conversation_id"),
        // v65 - a paid media call made in an incognito chat stays out of the archive.
        EphemeralScrubTarget("media_ledger", "conversation_id"),
        // v66 - a binned chat's side rows. Like the bin itself, they never belong to an incognito chat.
        EphemeralScrubTarget("chat_bin_link", "conversation_id"),
    )

    /**
     * v63 - the private day logs (app usage, places, coverage), and since v65 the 3-day
     * notification history (OTPs, private messages). They stay on the phone: every archive copy
     * has them emptied, the live database keeps them.
     */
    internal val PRIVATE_LOG_TABLES: List<String> =
        listOf("app_usage_day", "place_visit", "known_place", "observation_coverage", "notification_history")

    /**
     * Empties [PRIVATE_LOG_TABLES] in the snapshot copy at [destination], never the live DB.
     * With [keepNamedPlaces] the places he named stay (name and coordinates, no visits).
     */
    fun stripPrivateLogs(context: Context, destination: File, keepNamedPlaces: Boolean = false) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(destination.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup snapshot is corrupt")
        }.use { database -> scrubPrivateLogs(database, keepNamedPlaces) }
    }

    /**
     * The private-log scrub itself, on an open copy; fails closed if a row survives. With
     * [keepNamedPlaces] (encrypted, keys-included archives) `known_place` keeps the rows he
     * named, with their visit count and last-seen time cleared: place cues point at them.
     */
    internal fun scrubPrivateLogs(database: SupportSQLiteDatabase, keepNamedPlaces: Boolean = false) {
        zeroDeletedCells(database)
        PRIVATE_LOG_TABLES.forEach { table ->
            if (keepNamedPlaces && table == KNOWN_PLACE) {
                database.execSQL("DELETE FROM $KNOWN_PLACE WHERE named_by_owner = 0")
                database.execSQL("UPDATE $KNOWN_PLACE SET visits = 0, last_seen_at = NULL")
            } else {
                database.execSQL("DELETE FROM $table")
            }
        }
        PRIVATE_LOG_TABLES.forEach { table ->
            val where = if (keepNamedPlaces && table == KNOWN_PLACE) " WHERE named_by_owner = 0" else ""
            val left = database.query("SELECT count(*) FROM $table$where").use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            }
            check(left == 0L) { "private log scrub left $left row(s) in $table; refusing the backup" }
        }
    }

    private const val KNOWN_PLACE = "known_place"

    /**
     * Pinned approvals never ride an archive, whatever its options: on the same phone the
     * Keystore key survives, so a restored pin would pass its MAC, even one he revoked since.
     */
    internal val PIN_TABLES: List<String> = listOf("pinned_grants")

    /** Empties [PIN_TABLES] in the snapshot copy at [destination], never the live DB. */
    fun stripPins(context: Context, destination: File) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(destination.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup snapshot is corrupt")
        }.use { database -> scrubPins(database) }
    }

    /** The pin scrub itself, on an open copy (an archive's, or a staged restore's); fails closed. */
    internal fun scrubPins(database: SupportSQLiteDatabase) {
        zeroDeletedCells(database)
        PIN_TABLES.forEach { table -> database.execSQL("DELETE FROM $table") }
        PIN_TABLES.forEach { table ->
            val left = database.query("SELECT count(*) FROM $table").use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else -1L
            }
            check(left == 0L) { "pin scrub left $left row(s) in $table; refusing" }
        }
    }

    /**
     * A DELETE only unlinks a row's cells: unless SQLite zeroes them (secure_delete, which the
     * bundled build may not default to) the text stays in the file and rides the archive, and
     * cloud sync uploads it as is. The pragma is per connection, so every scrub turns it on for
     * its own; [vacuumSnapshot] then rebuilds the copy without its free pages.
     */
    private fun zeroDeletedCells(database: SupportSQLiteDatabase) {
        database.query("PRAGMA secure_delete = ON").use { it.moveToFirst() }
    }

    /**
     * Empties the rebuildable search caches in the snapshot copy at [destination], never the live
     * DB: the meaning-search vectors (`MessageEmbeddingEntity`, about 6 KB a message, barely
     * compressible) and the keyword index (`message_fts`, a second copy of every chat's text). A
     * restore rebuilds an empty keyword index and re-embeds the recent window in the background.
     * Best effort: a copy that keeps them is only bigger, so a failure is logged and the copy goes on.
     */
    fun stripDerivedCaches(context: Context, destination: File) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(destination.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        try {
            SQLiteDatabase.openDatabase(configuration, null) {
                error("Backup snapshot is corrupt")
            }.use { database -> scrubDerivedCaches(database) }
        } catch (e: Exception) {
            Log.w("DatabaseBackup", "the search caches stay in this copy; it is only bigger", e)
        }
    }

    /** The derived-cache scrub itself, on an open copy (tested against the real schema). */
    internal fun scrubDerivedCaches(database: SupportSQLiteDatabase) {
        database.execSQL("DELETE FROM MessageEmbeddingEntity")
        val ftsPresent = database.query(
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='message_fts'",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) > 0L else false }
        if (ftsPresent) database.execSQL("DELETE FROM message_fts")
    }

    /** The last scrub step: VACUUMs the snapshot copy at [destination] once every scrub has run. */
    fun vacuumSnapshot(context: Context, destination: File) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(destination.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup snapshot is corrupt")
        }.use { database -> vacuum(database) }
    }

    internal fun vacuum(database: SupportSQLiteDatabase) {
        database.execSQL("VACUUM")
    }

    /**
     * Drop ephemeral (incognito) conversations from a snapshot before it
     * rides into an archive. Runs on the standalone VACUUM INTO copy, never the live DB;
     * the conversation rows, their message nodes, their embedding cache and every derived
     * side-table row go.
     *
     * Throws instead of degrading: this runs inside the archive
     * creation, and the caller no longer swallows failures. A backup that cannot prove the
     * scrub ran must not be published.
     */
    fun stripEphemeral(context: Context, destination: File) {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(destination.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        // The trailing block of requery's openDatabase is its CORRUPTION handler (normalize below
        // uses it that way), not a "use" block. The scrub used to sit in it, so on any healthy
        // snapshot it never ran and incognito chats went into every archive holding the database.
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup snapshot is corrupt")
        }.use { database -> scrubEphemeral(database) }
    }

    /** The scrub itself, on an open copy of the database (tested against the real schema). */
    internal fun scrubEphemeral(database: SupportSQLiteDatabase) {
        zeroDeletedCells(database)
        EPHEMERAL_SCRUB_TARGETS.forEach { target ->
            database.execSQL(
                "DELETE FROM ${target.table} WHERE ${target.column} IN " +
                    "(SELECT id FROM conversationentity WHERE is_ephemeral = 1)",
            )
        }
        // A paid media call of an incognito chat deleted before its link was cleared on delete
        // still names a chat no row has: the copy drops that link (the call stays counted).
        database.execSQL(
            "UPDATE media_ledger SET conversation_id = NULL WHERE conversation_id IS NOT NULL " +
                "AND conversation_id NOT IN (SELECT id FROM conversationentity)",
        )
        // `her_project` rows are scrubbed by the loop above,
        // but their transcript children have no FK cascade: the log entries (which carry
        // the session text and `conv:<id>` evidence refs) and the session rows survived
        // into every archive. Remove the orphans once their project is gone.
        database.execSQL(
            "DELETE FROM her_project_log WHERE project_id NOT IN (SELECT id FROM her_project)",
        )
        database.execSQL(
            "DELETE FROM her_session WHERE project_id NOT IN (SELECT id FROM her_project)",
        )
        // Starred-message rows whose ref_key encodes a conversation id
        // (the favorites table deliberately has no FK; every conversation-delete path
        // must clean up explicitly, see FavoriteReclaim). `node:<conversationId>:<nodeId>`
        // is the only ref-key shape the app writes (NodeFavoriteAdapter).
        database.execSQL(
            "DELETE FROM favorites WHERE ref_key LIKE 'node:%' AND EXISTS (" +
                "SELECT 1 FROM conversationentity AS c WHERE c.is_ephemeral = 1 " +
                "AND favorites.ref_key LIKE 'node:' || c.id || ':%')",
        )
        // message_fts is a STANDALONE fts5 table (MessageFtsManager:
        // no `content=` option, so it keeps its own copy of the message text) and it rides
        // into the archive because the snapshot is a VACUUM INTO. Deleting the conversation
        // rows therefore left incognito text sitting in the search index, in the clear.
        // Reachable for rows indexed before the incognito gate: today's indexer refuses
        // ephemeral conversations, and the gate drops legacy rows lazily only when that
        // conversation is next saved.
        val ftsPresent = database.query(
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='message_fts'",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) > 0L else false }
        if (ftsPresent) {
            database.execSQL(
                "DELETE FROM message_fts WHERE conversation_id IN " +
                    "(SELECT id FROM conversationentity WHERE is_ephemeral = 1)",
            )
        }
        database.execSQL("DELETE FROM conversationentity WHERE is_ephemeral = 1")
        // Fail closed: prove the scrub, don't assume it.
        val remaining = database.query(
            "SELECT count(*) FROM conversationentity WHERE is_ephemeral = 1",
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else -1L
        }
        check(remaining == 0L) {
            "ephemeral archive scrub left $remaining incognito conversation row(s); refusing the backup"
        }
        // And prove the index is gone too: an FTS row whose
        // conversation no longer exists is incognito text that survived the scrub.
        if (ftsPresent) {
            val orphanFts = database.query(
                "SELECT count(*) FROM message_fts WHERE conversation_id NOT IN " +
                    "(SELECT id FROM conversationentity)",
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L }
            check(orphanFts == 0L) {
                "ephemeral archive scrub left $orphanFts orphaned search-index row(s); refusing the backup"
            }
        }
    }

    /**
     * The manifest's conversation index, read from the archived copy so it lists exactly the
     * conversations the archive holds (the live database moves on while the archive is written).
     */
    fun conversationRefs(context: Context, snapshot: File): List<BackupConversationRef> {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(snapshot.absolutePath, SQLiteDatabase.OPEN_READONLY),
        )
        return SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup snapshot is corrupt")
        }.use { database -> manifestConversationRefs(database) }
    }

    internal fun manifestConversationRefs(database: SupportSQLiteDatabase): List<BackupConversationRef> {
        val counts = mutableMapOf<String, Int>()
        database.query("SELECT conversation_id, COUNT(*) FROM message_node GROUP BY conversation_id").use { cursor ->
            while (cursor.moveToNext()) counts[cursor.getString(0)] = cursor.getInt(1)
        }
        val refs = mutableListOf<BackupConversationRef>()
        // Incognito conversations never appear in the manifest (the copy is
        // scrubbed before this runs; the filter keeps the rule explicit).
        database.query(
            "SELECT id, title, assistant_id, update_at FROM ConversationEntity WHERE is_ephemeral = 0",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                refs += BackupConversationRef(
                    id = id,
                    title = cursor.getString(1) ?: "",
                    assistantId = cursor.getString(2) ?: "",
                    updateAt = cursor.getLong(3),
                    messageCount = counts[id] ?: 0,
                )
            }
        }
        return refs
    }

    /** Only opens the staged copy. The caller must place its matching WAL beside it first. */
    fun normalize(context: Context, databaseFile: File) {
        require(databaseFile.isFile && databaseFile.length() > 0) { "Backup database is missing or empty" }
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READWRITE)
        )
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup database is corrupt")
        }.use { database ->
            checkpoint(database)
            database.query("PRAGMA integrity_check").use { cursor ->
                check(cursor.moveToFirst() && cursor.getString(0) == "ok" && !cursor.moveToNext()) {
                    "Backup database failed its integrity check"
                }
            }
        }
        removeSidecars(databaseFile)
    }

    fun checkpoint(database: SupportSQLiteDatabase) {
        database.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) {
                "Could not checkpoint the backup database"
            }
        }
    }

    fun removeSidecars(databaseFile: File) {
        // All connections must be closed and committed WAL data checkpointed before removal.
        check(File(databaseFile.path + "-wal").length() == 0L) { "Backup WAL was not fully checkpointed" }
        for (suffix in listOf("-wal", "-shm")) {
            val sidecar = File(databaseFile.path + suffix)
            check(!sidecar.exists() || sidecar.delete()) { "Could not remove staged database sidecar" }
        }
    }

    /**
     * Reads the SQLite header's `user_version` (offset 60,
     * big-endian) so a backup from a NEWER app build is rejected with a real explanation
     * before Room opens the file and throws a raw downgrade exception. Returns null for
     * anything that is not a plausible SQLite database (callers then leave the decision to
     * Room / the integrity check).
     */
    fun readSqliteUserVersion(databaseFile: File): Int? = runCatching {
        if (!databaseFile.isFile || databaseFile.length() < SQLITE_HEADER_MAX_BYTES) return null
        java.io.RandomAccessFile(databaseFile, "r").use { file ->
            val header = ByteArray(SQLITE_HEADER_MAX_BYTES)
            file.readFully(header)
            val magic = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
            if (!header.copyOfRange(0, magic.size).contentEquals(magic)) return null
            ((header[60].toInt() and 0xFF) shl 24) or
                ((header[61].toInt() and 0xFF) shl 16) or
                ((header[62].toInt() and 0xFF) shl 8) or
                (header[63].toInt() and 0xFF)
        }
    }.getOrNull()

    private const val SQLITE_HEADER_MAX_BYTES = 100
}

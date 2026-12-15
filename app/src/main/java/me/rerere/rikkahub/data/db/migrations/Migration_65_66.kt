package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER

/**
 * v65 -> v66.
 *
 *  - `message_node.has_pending_tool`: set on the rows whose messages hold a tool call still
 *    waiting on him, so "Waiting on you" reads the flagged rows through an index instead of every
 *    message on the phone. Existing rows are filled from their messages here, once.
 *  - `chat_bin_link`: a binned chat's side rows (saved artifacts, research reports, video tasks,
 *    stars, the compaction summary, the Telegram binding), kept with its "Recently deleted" entry
 *    so a restore brings the chat back whole.
 *
 * Stamped restores get the same shapes from ImportedDatabaseReconciler, which uses these
 * statements too.
 */
val Migration_65_66 = object : Migration(65, 66) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(V66Schema.ADD_HAS_PENDING_TOOL)
        // One full read of the messages, inside the opening transaction: logged, it is the slow step.
        val started = System.nanoTime()
        db.execSQL(V66Schema.FILL_HAS_PENDING_TOOL, arrayOf<Any>(PENDING_TOOL_JSON_MARKER))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        val rows = db.query("SELECT count(*) FROM `message_node`").use { if (it.moveToFirst()) it.getLong(0) else -1L }
        Log.i("Migration_65_66", "has_pending_tool filled from $rows message rows in $tookMs ms")
        db.execSQL(V66Schema.HAS_PENDING_TOOL_INDEX)
        db.execSQL(V66Schema.CHAT_BIN_LINK_TABLE)
        db.execSQL(V66Schema.CHAT_BIN_LINK_INDEX)
    }
}

/** The v66 statements, shared by the migration and the restore reconciler (DDL as Room exports it). */
internal object V66Schema {
    const val ADD_HAS_PENDING_TOOL =
        "ALTER TABLE `message_node` ADD COLUMN `has_pending_tool` INTEGER NOT NULL DEFAULT 0"

    /** Takes the pending marker as its one argument. */
    const val FILL_HAS_PENDING_TOOL =
        "UPDATE `message_node` SET `has_pending_tool` = 1 WHERE instr(`messages`, ?) > 0"

    const val HAS_PENDING_TOOL_INDEX =
        "CREATE INDEX IF NOT EXISTS `index_message_node_has_pending_tool` ON `message_node` (`has_pending_tool`)"

    const val CHAT_BIN_LINK_TABLE =
        "CREATE TABLE IF NOT EXISTS `chat_bin_link` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`conversation_id` TEXT NOT NULL, `table_name` TEXT NOT NULL, `row_json` TEXT NOT NULL)"

    const val CHAT_BIN_LINK_INDEX =
        "CREATE INDEX IF NOT EXISTS `index_chat_bin_link_conversation_id` ON `chat_bin_link` (`conversation_id`)"
}

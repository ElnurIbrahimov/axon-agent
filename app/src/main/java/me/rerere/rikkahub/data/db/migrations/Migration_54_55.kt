package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * audit/rooms (P1) - group conversations: membership, wake policy and host on the
 * conversation row.
 *
 * Three additive columns, no table rebuild:
 *  - `participants`  JSON array of assistant ids; `[]` = a normal 1:1 chat, which is what every
 *    existing row becomes. Nothing reads it until P2/P3, so this hop changes no behaviour.
 *  - `room_mode`     [me.rerere.rikkahub.room.RoomMode.wire]; `''` = NONE.
 *  - `room_host_id`  `''` = the conversation's own `assistant_id` is the host.
 *
 * The DEFAULTs are what make the upgrade a no-op for existing chats: a row written before this
 * hop decodes to "not a room" through `decodeParticipants`/`decodeRoomMode`/`decodeRoomHostId`.
 *
 * Stamped restores never run this chain - ImportedDatabaseReconciler.LATE_COLUMN_BACKFILLS
 * carries the same three ALTERs, guarded per column.
 */
val Migration_54_55 = object : Migration(54, 55) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `ConversationEntity` ADD COLUMN `participants` TEXT NOT NULL DEFAULT '[]'"
        )
        db.execSQL(
            "ALTER TABLE `ConversationEntity` ADD COLUMN `room_mode` TEXT NOT NULL DEFAULT ''"
        )
        db.execSQL(
            "ALTER TABLE `ConversationEntity` ADD COLUMN `room_host_id` TEXT NOT NULL DEFAULT ''"
        )
    }
}

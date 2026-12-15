package me.rerere.rikkahub.data.repository

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ChatBinLinkEntity
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Base64

/**
 * The rows of other tables a binned chat keeps (ChatBinLinkEntity): its saved artifacts, research
 * reports, video tasks, starred messages, compaction summary and Telegram binding. Each is copied
 * column by column (SELECT *, so a column added later rides along) while the chat is deleted, and
 * written back under the id the chat returns as.
 *
 * Runs inside the delete's or the restore's Room transaction, on its thread, so the raw statements
 * share the transaction's connection.
 */
internal object ChatBinLinks {

    /** A side table, how its rows of one chat are found ([where], one argument) and which column names the chat. */
    private class Side(val table: String, val where: String, val conversationColumn: String?, val arg: (String) -> String = { it })

    private val SIDES = listOf(
        Side("artifacts", "conversation_id = ?", "conversation_id"),
        Side("ResearchRunEntity", "conversationId = ?", "conversationId"),
        Side("VideoGenTaskEntity", "conversationId = ?", "conversationId"),
        Side("telegram_chats", "conversationId = ?", "conversationId"),
        Side("conversation_compaction", "conversation_id = ?", "conversation_id"),
        // A star is keyed "node:<chat>:<node>" (NodeFavoriteAdapter), with no chat column.
        Side("favorites", "instr(ref_key, ?) = 1", null) { "node:$it:" },
    )

    /** Every table a binned chat keeps rows of. */
    val TABLES: List<String> = SIDES.map { it.table }

    /** Copies [chatId]'s side rows into the bin under the same id. The delete removes the live ones. */
    suspend fun park(db: AppDatabase, chatId: String) {
        val sql = db.openHelper.writableDatabase
        val rows = buildList {
            for (side in SIDES) {
                sql.query(SimpleSQLiteQuery("SELECT * FROM `${side.table}` WHERE ${side.where}", arrayOf<Any>(side.arg(chatId)))).use { cursor ->
                    while (cursor.moveToNext()) {
                        add(ChatBinLinkEntity(conversationId = chatId, tableName = side.table, rowJson = parked(side.table, rowOf(cursor)).toString()))
                    }
                }
            }
        }
        if (rows.isNotEmpty()) db.chatBinDao().insertLinks(rows)
    }

    /**
     * Writes [binId]'s side rows back for the chat now at [target]; [nodeIds] maps the node ids
     * that had to change on the way back. A row whose key a live row holds now stays out: a
     * Telegram chat bound to a newer conversation meanwhile keeps that binding.
     */
    suspend fun putBack(db: AppDatabase, binId: String, target: String, nodeIds: Map<String, String>) {
        val sql = db.openHelper.writableDatabase
        val columns = HashMap<String, Set<String>>()
        for (link in db.chatBinDao().links(binId)) {
            val side = SIDES.firstOrNull { it.table == link.tableName }
            val row = runCatching { JsonInstant.parseToJsonElement(link.rowJson).jsonObject }.getOrNull()
            if (side == null || row == null) {
                Logging.log(TAG, "binned chat $binId: a ${link.tableName} row could not be read back; it stays out")
                continue
            }
            val known = columns.getOrPut(side.table) { columnsOf(sql, side.table) }
            val values = ContentValues()
            for ((name, value) in refiled(side, row, target, nodeIds)) {
                if (name in known) values.putJson(name, value)
            }
            sql.insert(side.table, SQLiteDatabase.CONFLICT_IGNORE, values)
        }
    }

    /**
     * A research run running or planned when its chat went to the bin stopped with it (its work
     * and checkpoint were released): it comes back failed, as a run cut short by a process death
     * does, not as something that looks like it is still going. A video task keeps its status: the
     * provider job goes on, and the poll starts again when the chat comes back.
     */
    private fun parked(table: String, row: JsonObject): JsonObject {
        if (table != "ResearchRunEntity") return row
        val status = (row["status"] as? JsonPrimitive)?.content
        if (status != ResearchRunEntity.STATUS_RUNNING && status != ResearchRunEntity.STATUS_PLANNED) return row
        return JsonObject(row + mapOf("status" to JsonPrimitive(ResearchRunEntity.STATUS_FAILED), "error" to JsonPrimitive("interrupted")))
    }

    /** [row] filed under [target], its node references mapped through [nodeIds]. */
    private fun refiled(side: Side, row: JsonObject, target: String, nodeIds: Map<String, String>): Map<String, JsonElement> {
        val out = row.toMutableMap()
        side.conversationColumn?.let { out[it] = JsonPrimitive(target) }
        when (side.table) {
            "conversation_compaction" -> for (column in listOf("tail_start_node_id", "source_end_node_id")) {
                val node = (row[column] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
                nodeIds[node]?.let { out[column] = JsonPrimitive(it) }
            }
            "favorites" -> {
                val oldKey = (row["ref_key"] as? JsonPrimitive)?.content ?: return out
                val oldNode = oldKey.removePrefix("node:").substringAfter(':')
                val node = nodeIds[oldNode] ?: oldNode
                val key = "node:$target:$node"
                out["ref_key"] = JsonPrimitive(key)
                if ((row["id"] as? JsonPrimitive)?.content == oldKey) out["id"] = JsonPrimitive(key)
                val ref = runCatching { JsonInstant.parseToJsonElement(row["ref_json"]!!.jsonPrimitive.content).jsonObject }.getOrNull()
                if (ref != null) {
                    out["ref_json"] = JsonPrimitive(JsonObject(ref + mapOf("conversationId" to JsonPrimitive(target), "nodeId" to JsonPrimitive(node))).toString())
                }
            }
        }
        return out
    }

    private fun rowOf(cursor: Cursor): JsonObject = buildJsonObject {
        for (i in 0 until cursor.columnCount) {
            val name = cursor.getColumnName(i)
            when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> put(name, JsonNull)
                Cursor.FIELD_TYPE_INTEGER -> put(name, JsonPrimitive(cursor.getLong(i)))
                Cursor.FIELD_TYPE_FLOAT -> put(name, JsonPrimitive(cursor.getDouble(i)))
                Cursor.FIELD_TYPE_BLOB -> put(name, buildJsonObject { put(BLOB, JsonPrimitive(Base64.getEncoder().encodeToString(cursor.getBlob(i)))) })
                else -> put(name, JsonPrimitive(cursor.getString(i)))
            }
        }
    }

    private fun ContentValues.putJson(name: String, value: JsonElement) {
        if (value is JsonNull) return putNull(name)
        if (value is JsonObject) return put(name, Base64.getDecoder().decode(value[BLOB]!!.jsonPrimitive.content))
        val primitive = value as? JsonPrimitive ?: return put(name, value.toString())
        if (primitive.isString) return put(name, primitive.content)
        val whole = primitive.longOrNull
        if (whole != null) return put(name, whole)
        val real = primitive.doubleOrNull
        if (real != null) return put(name, real)
        put(name, primitive.content)
    }

    private fun columnsOf(sql: SupportSQLiteDatabase, table: String): Set<String> =
        sql.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(nameIndex)) }
        }

    private const val BLOB = "blob"
    private const val TAG = "ChatBinLinks"
}

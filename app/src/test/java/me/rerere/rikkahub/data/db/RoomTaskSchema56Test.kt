package me.rerere.rikkahub.data.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-3 - schema v56: the room work board.
 *
 * The version constants are not pinned as text any more: MigrationChainRobolectricTest opens a
 * migrated database and checks that `AppDatabase.version`, `DATABASE_SCHEMA_VERSION` and
 * `LATEST_SCHEMA_VERSION` agree. What stays here is the board's intended shape in 56.json. The
 * restore path (a restored file is stamped straight to the current version and never walks the
 * chain) is run for real by ReconcilerStampedRestoreTest.
 */
class RoomTaskSchema56Test {

    private fun roomTaskEntity(): kotlinx.serialization.json.JsonObject {
        // app/schemas is on the unit-test classpath (see app/build.gradle.kts).
        val text = javaClass.classLoader!!
            .getResourceAsStream("me.rerere.rikkahub.data.db.AppDatabase/56.json")!!
            .bufferedReader()
            .use { it.readText() }
        val database = Json.parseToJsonElement(text).jsonObject["database"]!!.jsonObject
        assertEquals("exported schema version", 56, database["version"]!!.jsonPrimitive.content.toInt())
        return database["entities"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["tableName"]!!.jsonPrimitive.content == "room_tasks" }
    }

    @Test
    fun `the board table carries its columns with the right nullability`() {
        val fields = roomTaskEntity()["fields"]!!.jsonArray
            .map { it.jsonObject }
            .associateBy { it["columnName"]!!.jsonPrimitive.content }

        val required = listOf(
            "id", "conversation_id", "round_id", "title", "detail", "owner_member", "status",
            "blocked_on", "result", "created_by", "attempts", "claimed_at_ms", "lease_until_ms",
            "run_id", "created_at_ms", "updated_at_ms",
        )
        required.forEach { name -> assertTrue("missing column $name", fields.containsKey(name)) }

        // Only these are NOT NULL: an unknown owner, an absent lease and an empty result are all
        // real states, and a NOT NULL there would force the store to invent values for them.
        val notNull = listOf("id", "conversation_id", "title", "status", "attempts", "created_at_ms", "updated_at_ms")
        notNull.forEach { name ->
            assertTrue("$name must be NOT NULL", fields[name].isNotNullField())
        }
        // Room OMITS `notNull` when it is false, so the absence of the key is the nullable case.
        (required - notNull.toSet()).forEach { name ->
            assertTrue("$name must be nullable", !fields[name].isNotNullField())
        }
    }

    private fun kotlinx.serialization.json.JsonObject?.isNotNullField(): Boolean =
        this?.get("notNull")?.jsonPrimitive?.content?.toBoolean() ?: false

    @Test
    fun `the board is indexed by conversation, status and owner`() {
        val indices = roomTaskEntity()["indices"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            .toSet()
        assertEquals(
            setOf("idx_room_tasks_conversation", "idx_room_tasks_status", "idx_room_tasks_owner"),
            indices,
        )
    }
}

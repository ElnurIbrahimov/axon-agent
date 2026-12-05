package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** M5 - the agent can list, add and close the owner's open loops; only changes ask. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentsToolTest {

    private lateinit var db: AppDatabase
    private lateinit var store: CommitmentStore

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = CommitmentStore(db.commitmentDao())
    }

    @After
    fun tearDown() = db.close()

    private fun call(args: String): JsonObject = runBlocking {
        val part = commitmentsTool(store, "conv-1").execute(Json.parseToJsonElement(args)).single() as UIMessagePart.Text
        Json.parseToJsonElement(part.text).jsonObject
    }

    @Test
    fun `listing never asks, changes do`() {
        val tool = commitmentsTool(store, null)
        assertFalse(tool.needsApproval(Json.parseToJsonElement("""{"action":"list"}""")))
        assertTrue(tool.needsApproval(Json.parseToJsonElement("""{"action":"add","text":"x"}""")))
        assertTrue(tool.needsApproval(Json.parseToJsonElement("""{"action":"close","id":"x"}""")))
    }

    @Test
    fun `a loop is added, listed by due date and closed`() {
        val later = call("""{"action":"add","text":"Send Kamran the contract","due":"2026-12-03T18:30"}""")
        assertEquals("verified", later["effect"]?.jsonPrimitive?.content)
        call("""{"action":"add","text":"Call the dentist","due":"2026-12-01"}""")
        call("""{"action":"add","text":"Read the Q4 report"}""")

        val listed = call("""{"action":"list"}""")
        assertEquals(3, listed["count"]?.jsonPrimitive?.content?.toInt())
        val loops = listed["loops"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Call the dentist", "Send Kamran the contract", "Read the Q4 report"), loops.map { it["text"]!!.jsonPrimitive.content })
        assertEquals("2026-12-01T09:00", loops[0]["due"]!!.jsonPrimitive.content)
        assertNull(loops[2]["due"])

        val closed = call("""{"action":"close","id":"${later["id"]!!.jsonPrimitive.content}"}""")
        assertEquals("verified", closed["effect"]?.jsonPrimitive?.content)
        assertEquals(2, call("""{"action":"list"}""")["count"]?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `bad input is refused, not guessed`() {
        assertEquals("unknown_id", call("""{"action":"close","id":"nope"}""")["error"]?.jsonPrimitive?.content)
        assertEquals("bad_due", call("""{"action":"add","text":"x","due":"next friday"}""")["error"]?.jsonPrimitive?.content)
        assertEquals("text_required", call("""{"action":"add"}""")["error"]?.jsonPrimitive?.content)
        assertEquals("unknown_action", call("""{"action":"purge"}""")["error"]?.jsonPrimitive?.content)
        assertEquals(0, call("""{"action":"list"}""")["count"]?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `a due date reads as a local day and time`() {
        val zone = ZoneId.of("Asia/Baku")
        assertEquals(
            LocalDateTime.of(2026, 12, 3, 18, 30).atZone(zone).toInstant().toEpochMilli(),
            commitmentDueMs("2026-12-03T18:30", zone),
        )
        assertEquals(LocalDateTime.of(2026, 12, 3, 9, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), commitmentDueMs("2026-12-03", ZoneOffset.UTC))
        assertNull(commitmentDueMs("2026-12-03T25:00", zone))
        assertNull(commitmentDueMs("2026-02-30", zone))
    }
}

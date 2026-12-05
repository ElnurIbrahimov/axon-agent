package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.ai.memory.probes.ProbeTypes
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 1.6 - the nightly "make testable" call only proposes; code keeps what fits the fixed probe
 * list, the offered ids and real commitments, and the ledger schedules it by kind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MakeTestableTest {

    private val zone = ZoneId.of("Asia/Baku")

    @Test
    fun `only valid proposals for offered beliefs survive`() {
        val answer = """Here: {"tests":[
            {"id":1,"type":"chat_topic","params":{"keywords":["Bakı","x"]}},
            {"id":2,"type":"commitment_done","params":{"id":"c-9"}},
            {"id":3,"type":"commitment_done","params":{"id":"made-up"}},
            {"id":4,"type":"calendar_kept","params":{"title":"Dentist","begin":"2026-12-03T15:30"}},
            {"id":5,"type":"ask","params":{"question":"Do you still live in Berlin?"}},
            {"id":6,"type":"none"},
            {"id":7,"type":"read_his_mail","params":{}},
            {"id":99,"type":"chat_topic","params":{"keywords":["Berlin"]}},
            {"id":8,"type":"call_with","params":{"contact":"İlqar","dir":"sideways"}}
        ]}"""
        val out = MakeTestable.parse(answer, offeredIds = (1..8).toSet(), commitmentIds = setOf("c-9"), zone = zone)

        val chat = (out[1] as MakeTestable.Proposal.Test).spec
        assertEquals(ProbeTypes.CHAT_TOPIC, chat.type)
        assertEquals("[\"Bakı\"]", chat.params["keywords"].toString())
        assertEquals(ProbeTypes.COMMITMENT_DONE, (out[2] as MakeTestable.Proposal.Test).spec.type)
        val calendar = (out[4] as MakeTestable.Proposal.Test).spec
        assertEquals(
            java.time.LocalDateTime.of(2026, 12, 3, 15, 30).atZone(zone).toInstant().toEpochMilli(),
            (calendar.params["begin_ms"] as JsonPrimitive).longOrNull,
        )
        assertEquals("Do you still live in Berlin?", (out[5] as MakeTestable.Proposal.Test).spec.question)
        assertEquals(MakeTestable.Proposal.None, out[6])
        // A made-up commitment, an unknown probe, an id never offered, a bad direction: dropped.
        for (id in listOf(3, 7, 99, 8)) assertNull("#$id", out[id])
        assertTrue(MakeTestable.parse("no json here", setOf(1), emptySet(), zone).isEmpty())
    }

    @Test
    fun `the prompt stays bounded and lists the fixed probes`() {
        val rows = (1..10).map { id ->
            id to MemoryEntity(id = id, assistantId = "a1", content = "User fact $id " + "y".repeat(1_000))
        }
        val prompt = MakeTestable.prompt(rows, listOf("c-1" to "Send the draft"), LocalDate.of(2026, 11, 22))
        assertTrue(prompt.length <= MakeTestable.PROMPT_MAX_CHARS)
        for (type in ProbeTypes.PROBES + ProbeTypes.ASK) assertTrue(type, prompt.contains("- $type "))
        assertTrue(prompt.contains("id=c-1: Send the draft"))
    }

    @Test
    fun `health, archived and recently checked beliefs are not offered`() {
        val now = 100L * 24 * 60 * 60 * 1000
        fun belief(id: Int, meta: String? = null, test: String? = null) = MemoryBeliefEntity(
            memoryId = id, sourceType = "said", conf0 = 0.85, confidence = 0.85, testJson = test, metaJson = meta, createdAt = 0, updatedAt = 0,
        )
        val memories = mapOf(
            1 to MemoryEntity(id = 1, assistantId = "a1", content = "User lives in Berlin", usedCount = 3),
            2 to MemoryEntity(id = 2, assistantId = "a1", content = "User is allergic to penicillin"),
            3 to MemoryEntity(id = 3, assistantId = "a1", content = "User liked Vim once", tags = "archived"),
            4 to MemoryEntity(id = 4, assistantId = "a1", content = "User plays chess"),
            5 to MemoryEntity(id = 5, assistantId = "a1", content = "User drinks tea"),
        )
        val beliefs = listOf(
            belief(1),
            belief(2),
            belief(3),
            belief(4, meta = BeliefMeta.with(null, BeliefMeta.TESTABLE_CHECKED_AT, JsonPrimitive(now - 1_000))),
            belief(5, test = "{}"),
        )
        assertEquals(listOf(1), MakeTestable.candidates(beliefs, memories, now).map { it.first.memoryId })
    }

    @Test
    fun `the runner schedules what the model proposed and remembers what it could not test`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val testable = repo.addMemory("a1", "User often talks about Bakı").id
            val untestable = repo.addMemory("a1", "User likes the colour green").id
            val now = System.currentTimeMillis()
            var asked: String? = null
            val night = MakeTestableRunner(repo.beliefs!!, db.beliefDao(), db.memoryDao(), db.commitmentDao()).run(
                ask = { prompt ->
                    asked = prompt
                    """{"tests":[{"id":$testable,"type":"chat_topic","params":{"keywords":["Bakı"]}},{"id":$untestable,"type":"none"}]}"""
                },
                nowMs = now,
            )
            assertNotNull(asked)
            assertEquals(TestableNight(offered = 2, scheduled = 1, none = 1), night)
            val scheduled = db.beliefDao().getBelief(testable)!!
            assertEquals(ProbeTypes.CHAT_TOPIC, RetestSpec.parse(scheduled.testJson)!!.type)
            assertEquals(now + 7L * 24 * 60 * 60 * 1000, scheduled.nextTestAt)
            val skipped = db.beliefDao().getBelief(untestable)!!
            assertNull(skipped.testJson)
            assertEquals(now, BeliefMeta.long(skipped.metaJson, BeliefMeta.TESTABLE_CHECKED_AT))
            assertEquals(
                "Bakı",
                (RetestSpec.parse(scheduled.testJson)!!.params["keywords"] as kotlinx.serialization.json.JsonArray)
                    .first().let { (it as JsonPrimitive).contentOrNull },
            )
        } finally {
            db.close()
        }
    }
}

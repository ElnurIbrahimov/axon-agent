package me.rerere.rikkahub.data.ai.memory

import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric for android.util.Log in the store's error paths.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class JournalAndKindsTest {
    private val zone = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 11, 6) // a Friday

    private fun day(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()

    @Test
    fun `kinds and the archive mark are read from the tags`() {
        assertEquals("person", memoryKindOf("kind:person,family"))
        assertNull(memoryKindOf("kind:weird,work"))
        assertNull(memoryKindOf(null))
        assertTrue(isArchivedMemory("kind:fact,archived"))
        assertFalse(isArchivedMemory("archived-ish"))
    }

    @Test
    fun `a row fades only when old, unpinned and rarely used`() {
        val now = day(today)
        val old = day(today.minusDays(120))
        assertTrue(shouldArchiveMemory(pinned = false, usedCount = 0, lastTouchedMs = old, nowMs = now))
        assertFalse(shouldArchiveMemory(pinned = true, usedCount = 0, lastTouchedMs = old, nowMs = now))
        assertFalse(shouldArchiveMemory(pinned = false, usedCount = 5, lastTouchedMs = old, nowMs = now))
        assertFalse(shouldArchiveMemory(pinned = false, usedCount = 0, lastTouchedMs = day(today.minusDays(10)), nowMs = now))
    }

    @Test
    fun `questions point at the memory types they are after`() {
        assertTrue("person" in queryIntentKinds("Who is my sister married to?"))
        assertTrue("procedure" in queryIntentKinds("how do I deploy the app"))
        assertTrue("preference" in queryIntentKinds("which coffee do I prefer"))
        assertTrue("decision" in queryIntentKinds("what did I decide about the car"))
        assertTrue(queryIntentKinds("tell me a joke").isEmpty())
    }

    @Test
    fun `named times become windows`() {
        assertEquals(day(today.minusDays(1)) until day(today), queryTimeWindow("what did I do yesterday", today, zone))
        // Last week = Monday 26 Oct .. Monday 2 Nov.
        assertEquals(day(LocalDate.of(2026, 10, 26)) until day(LocalDate.of(2026, 11, 2)), queryTimeWindow("plans from last week", today, zone))
        assertEquals(day(LocalDate.of(2026, 3, 1)) until day(LocalDate.of(2026, 4, 1)), queryTimeWindow("what was true in March", today, zone))
        // A month still ahead this year means last year's.
        assertEquals(day(LocalDate.of(2025, 12, 1)) until day(LocalDate.of(2026, 1, 1)), queryTimeWindow("back in December", today, zone))
        assertEquals(day(LocalDate.of(2026, 3, 1)) until day(today.plusDays(1)), queryTimeWindow("everything since march", today, zone))
        assertEquals(day(today.minusDays(3)) until day(today.minusDays(2)), queryTimeWindow("3 days ago", today, zone))
        assertNull(queryTimeWindow("you may want to rest", today, zone))
    }

    @Test
    fun `a journal op parses with its fields and a kind rides an add`() {
        val ops = parseExtractionOps(
            """{"ops":[
              {"op":"add","content":"User's sister is Nigar","kind":"person"},
              {"op":"journal","type":"prediction","content":"User expects the ARC run to beat 40%","category":"Tech!","confidence":80,"check_by":"2026-12-01"},
              {"op":"journal","type":"wish","content":"User wishes for snow this year"}
            ]}""",
        )
        assertEquals(2, ops.size)
        assertEquals("person", (ops[0] as MemoryOp.Add).kind)
        val journal = ops[1] as MemoryOp.Journal
        assertEquals("prediction", journal.type)
        assertEquals("tech", journal.category)
        assertEquals(0.8, journal.confidence!!, 1e-9)
        assertEquals("2026-12-01", journal.checkBy)
    }

    @Test
    fun `the extraction rules teach kinds and the journal with today's date`() {
        val prompt = buildString { appendMemoryExtractionRules(today) }
        assertTrue(prompt.contains("\"kind\""))
        assertTrue(prompt.contains("\"op\":\"journal\""))
        assertTrue(prompt.contains("today is 2026-11-06"))
    }

    @Test
    fun `check days fall back to thirty days when missing or silly`() {
        assertEquals("2026-12-01", journalCheckBy("2026-12-01", today))
        assertEquals("2026-12-06", journalCheckBy(null, today))
        assertEquals("2026-12-06", journalCheckBy("next week", today))
        assertEquals("2026-12-06", journalCheckBy("2020-01-01", today))
    }

    private fun entry(id: String, category: String, outcome: String?, confidence: Double? = null, checkBy: String = "2026-11-01") =
        JournalEntry(id = id, statement = "call $id", type = "prediction", category = category, confidence = confidence, madeAtMs = 0, checkBy = checkBy, outcome = outcome)

    @Test
    fun `the track record counts partly as half and shows stated confidence`() {
        val entries = listOf(
            entry("1", "tech", "right", 0.9),
            entry("2", "tech", "wrong", 0.7),
            entry("3", "tech", "partly"),
            entry("4", "timeline", "wrong", 0.8),
            entry("5", "timeline", null),
        )
        val records = trackRecord(entries)
        assertEquals(TRACK_RECORD_ALL, records[0].category)
        assertEquals(4, records[0].resolved)
        assertEquals(1.5 / 4, records[0].score, 1e-9)
        assertEquals(0.8, records[0].avgConfidence!!, 1e-9)
        assertEquals("tech", records[1].category)
        assertEquals(0.5, records[1].score, 1e-9)
        val line = trackRecordLine(records)!!
        assertTrue(line, line.contains("overall 38% right over 4 calls (said 80% sure on average)"))
        assertTrue(line, line.contains("tech 50% right over 3 calls"))
        assertFalse(line, line.contains("timeline"))
        assertNull(trackRecordLine(trackRecord(entries.take(2))))
    }

    @Test
    fun `due calls are the open ones whose day has come`() {
        val due = dueJournalEntries(
            listOf(entry("a", "x", null, checkBy = "2026-11-06"), entry("b", "x", null, checkBy = "2026-11-07"), entry("c", "x", "right")),
            today,
        )
        assertEquals(listOf("a"), due.map { it.id })
    }

    @Test
    fun `the store keeps calls, skips repeats, records outcomes and survives a reload`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("journal").toFile()
        val store = JournalStore(dir)
        val first = store.addEntry("User decided to ship the beta on Friday", "decision", "work", null, "2026-11-13", "c1")
        assertNotNull(first)
        assertNull(store.addEntry("User decided to ship the beta on Friday.", "decision", "work", null, "2026-11-13", "c2"))
        store.setOutcome(first!!.id, "right")
        store.saveEpisode(DayEpisode(date = "2026-11-05", summary = "Worked on the beta."))
        store.saveEpisode(DayEpisode(date = "2026-11-05", summary = "Shipped the beta build."))

        val reloaded = JournalStore(dir)
        assertEquals("right", reloaded.allEntries().single().outcome)
        assertEquals(listOf("Shipped the beta build."), reloaded.allEpisodes().map { it.summary })
        val prompt = buildJournalPrompt(reloaded.allEntries(), reloaded.allEpisodes(), today)
        assertTrue(prompt.contains("Yesterday (from the nightly journal): Shipped the beta build."))
        dir.deleteRecursively()
    }

    @Test
    fun `day pages past the live cap move to the archive instead of being dropped`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("journal").toFile()
        val store = JournalStore(dir)
        val first = LocalDate.of(2026, 1, 1)
        repeat(125) { day -> store.saveEpisode(DayEpisode(date = first.plusDays(day.toLong()).toString(), summary = "Day $day")) }

        assertEquals(120, store.allEpisodes().size)
        val archived = File(dir, "episodes-archive.json").readBytes().decodeToString()
        assertTrue("the oldest day is kept in the archive", archived.contains("\"2026-01-01\""))
        assertTrue(archived.contains("\"2026-01-05\""))
        assertFalse("the archive holds only what left the live list", archived.contains("\"2026-01-06\""))
        dir.deleteRecursively()
    }

    @Test
    fun `an unreadable journal file is set aside, not overwritten`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("journal").toFile()
        File(dir, "entries.json").writeText("{not json")
        val store = JournalStore(dir)
        assertTrue(store.allEntries().isEmpty())
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("entries.json.unreadable-") })
        dir.deleteRecursively()
    }

    @Test
    fun `the system tags are not words a message can match`() {
        // "kind:person" and "archived" were matched as words, so any message saying "person",
        // "kind" or "archived" pulled up every row of that kind (or the whole archive).
        val row = me.rerere.rikkahub.data.db.entity.MemoryEntity(
            assistantId = "a",
            content = "Nigar is my sister",
            tags = "kind:person,archived,family",
        )
        val words = me.rerere.rikkahub.data.repository.memoryCandidateWords(row, entityNames = null)
        assertTrue(words.toString(), "family" in words && "nigar" in words)
        assertFalse(words.toString(), "person" in words || "kind" in words || "archived" in words)
    }
}

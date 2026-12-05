package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import me.rerere.rikkahub.data.ai.tools.MemoryAsOf
import me.rerere.rikkahub.data.ai.tools.endOfDayMs
import me.rerere.rikkahub.data.ai.tools.memoryAsOf
import me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** D1 importance (a system tag like the kind) and D2 reading a memory as of a past day. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryImportanceTest {

    @Test
    fun `importance rides an add or update, only as 1 or 3`() {
        val ops = parseExtractionOps(
            """{"ops":[
                {"op":"add","content":"User is allergic to penicillin","importance":3},
                {"op":"add","content":"User had pasta for lunch today","importance":1},
                {"op":"add","content":"User works as a designer","importance":2}
            ]}""",
        )
        assertEquals(listOf(3, 1, null), ops.map { (it as MemoryOp.Add).importance })
        // At most three ops a reply: the update is its own extraction.
        val update = parseExtractionOps(
            """{"ops":[{"op":"update","id":4,"content":"User's sister Sarah teaches now","importance":"3"}]}""",
        ).single() as MemoryOp.Update
        assertEquals(3, update.importance)
        assertTrue(buildMemoryExtractionPrompt("User: hi").contains("\"importance\": 3 for what must never be forgotten"))
    }

    @Test
    fun `importance is a system tag, hidden from the owner's tags, and weighs recall`() {
        assertEquals("importance:high", importanceTag(3))
        assertEquals("importance:low", importanceTag(1))
        assertNull(importanceTag(2))
        assertEquals(IMPORTANCE_HIGH, memoryImportanceOf("kind:fact,importance:high,travel"))
        assertEquals(IMPORTANCE_NORMAL, memoryImportanceOf("travel"))
        assertEquals(listOf("travel"), userTags("kind:fact,importance:high,travel"))
        assertTrue(importanceFactor("importance:high") > importanceFactor(null))
        assertTrue(importanceFactor("importance:low") < importanceFactor(null))
    }

    private fun revision(content: String, from: Long?, to: Long, reason: String = "conflict") =
        MemoryRevisionEntity(memoryId = 1, content = content, validFrom = from, validTo = to, reason = reason, createdAt = 0)

    @Test
    fun `a memory read as of a past day gives what it said then`() {
        val history = listOf(
            revision("User lives in Berlin", from = 100, to = 500),
            revision("User lives in Paris", from = 500, to = 900),
        )
        assertEquals(MemoryAsOf.Earlier("User lives in Berlin"), memoryAsOf(createdAt = 50, history = history, atMs = 300))
        assertEquals(MemoryAsOf.Earlier("User lives in Paris"), memoryAsOf(createdAt = 50, history = history, atMs = 700))
        assertEquals("after the last change it says what it says now", MemoryAsOf.Same, memoryAsOf(50, history, 1_000))
        assertEquals(MemoryAsOf.NotKnown, memoryAsOf(createdAt = 2_000, history = history, atMs = 1_000))
        assertEquals("a deletion is not an earlier text", MemoryAsOf.Same, memoryAsOf(50, listOf(revision("x", 100, 500, reason = "delete")), 300))
    }

    @Test
    fun `as_of takes a whole day`() {
        val end = endOfDayMs("2026-03-15")!!
        val start = endOfDayMs("2026-03-14")!! + 1
        assertEquals(24L * 60 * 60 * 1000 - 1, end - start)
        assertNull(endOfDayMs("March"))
    }
}

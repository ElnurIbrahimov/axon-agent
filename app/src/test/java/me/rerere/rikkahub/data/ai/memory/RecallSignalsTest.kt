package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M22 - recall signals: buckets, arm precedence, code round-trip, wiring. */
class RecallSignalsTest {

    @Test
    fun `score buckets are coarse and floor-anchored`() {
        assertEquals(ScoreBucket.STRONG, scoreBucketFor(0.6))
        assertEquals(ScoreBucket.CLOSE, scoreBucketFor(0.4))
        assertEquals(ScoreBucket.WEAK, scoreBucketFor(0.1))
        assertEquals(ScoreBucket.NONE, scoreBucketFor(0.0))
    }

    @Test
    fun `arm precedence follows the pipeline`() {
        assertEquals(RecallArm.SIMILARITY, rankRecallSignal(0.5, 0, 0.0, emptyList()).arm)
        assertEquals(RecallArm.KEYWORD, rankRecallSignal(0.0, 1, 0.0, emptyList()).arm)
        assertEquals(RecallArm.EARLIER_MESSAGE, rankRecallSignal(0.0, 0, 0.4, emptyList()).arm)
        val entity = rankRecallSignal(0.0, 0, 0.0, listOf("Sarah"))
        assertEquals(RecallArm.ENTITY, entity.arm)
        assertEquals("Sarah", entity.detail)
        assertEquals(RecallArm.KEYWORD, rankRecallSignal(0.0, 0, 0.0, emptyList()).arm)
        // A floor-strength vector match beats a keyword hit (pipeline order).
        assertEquals(RecallArm.SIMILARITY, rankRecallSignal(0.4, 3, 0.0, emptyList()).arm)
    }

    @Test
    fun `codes round-trip and malformed entries drop`() {
        val signal = RecallSignal(RecallArm.ENTITY, ScoreBucket.CLOSE, "Sarah")
        val code = encodeSignal(12, signal)
        val decoded = decodeSignals(listOf(code, "garbage", "1:NOPE:X:"))
        assertEquals(1, decoded.size)
        assertEquals(12, decoded[0].id)
        assertEquals(RecallArm.ENTITY, decoded[0].arm)
        assertEquals(ScoreBucket.CLOSE, decoded[0].bucket)
        assertEquals("Sarah", decoded[0].detail)
    }

    @Test
    fun `cache stores and resolves signals per conversation`() {
        val cache = RecallSignalCache()
        cache.record("conv-a", mapOf(7 to RecallSignal(RecallArm.PINNED)))
        assertEquals(RecallArm.PINNED, cache.signalFor("conv-a", 7)?.arm)
        // deep-20 C21b - another conversation can never read this one's signals.
        assertNull(cache.signalFor("conv-b", 7))
        assertNull(cache.signalFor("conv-a", 8))
    }

    @Test
    fun `cache is bounded to the most recent conversations`() {
        val cache = RecallSignalCache()
        repeat(12) { i -> cache.record("c$i", mapOf(1 to RecallSignal(RecallArm.PINNED))) }
        assertNull("oldest evicted", cache.signalFor("c0", 1))
        assertEquals(RecallArm.PINNED, cache.signalFor("c11", 1)?.arm)
    }

    @Test
    fun `annotation persistence and surface wiring pins`() {
        val ann = java.io.File("../ai/src/main/java/me/rerere/ai/ui/UIMessageAnnotation.kt").readText().replace("\r\n", "\n")
        assertTrue(ann.contains("val signals: List<String> = emptyList()"))
        val loop = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(loop.contains("encodeSignal(memoryId, signal)"))
        val repo = java.io.File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("RecallSignalCache.shared.record(conversationKey ?: RecallSignalCache.DEFAULT_KEY, signalMap)"))
        assertTrue(repo.contains("noSignalFallback(rest, limit)"))
        val sheet = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/message/MemoryRecallSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("recallSignalLabel"))
        val trace = java.io.File("src/main/java/me/rerere/rikkahub/ui/components/message/MessageTrace.kt").readText().replace("\r\n", "\n")
        assertTrue(trace.contains("memorySignals = recalled.flatMap"))
    }
}

package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M18 - trivial-turn recall guard + the recall relevance floor wiring. */
class RecallFloorTest {

    @Test
    fun `greetings and acks are trivial`() {
        for (t in listOf("ok", "ok fine", "thanks", "thanks!", "yes do it", "continue", "sure", "nice", "👍")) {
            assertTrue("expected trivial: $t", isTrivialRecallQuery(t))
        }
    }

    @Test
    fun `real queries are not trivial`() {
        for (t in listOf(
            "who is sarah",
            "in Baku",
            "tell me about the trip plan",
            "when is my dentist appointment",
            "5 things to pack",
            "email sarah@work.com",
            "explain the pricing change",
            "what did we discuss yesterday",
            "did I pay the rent",
        )) {
            assertFalse("expected non-trivial: $t", isTrivialRecallQuery(t))
        }
    }

    @Test
    fun `empty is trivial`() {
        assertTrue(isTrivialRecallQuery("   "))
    }

    @Test
    fun `cjk turns are content unless they are short greetings`() {
        // deep-20 C21c - Chinese/Japanese/Korean questions have no spaces and no case;
        // the ASCII heuristics used to mark them trivial and recall was skipped entirely.
        for (t in listOf(
            "今天天气怎么样",
            "明天去巴库的行程",
            "帮我找一下上周的笔记",
            "那个项目进展如何",
            "关于数据库迁移的决定",
        )) {
            assertFalse("expected non-trivial: $t", isTrivialRecallQuery(t))
        }
        assertFalse("fullwidth question mark", isTrivialRecallQuery("是吗？"))
        for (t in listOf("你好", "谢谢", "好的", "嗯", "收到", "晩安")) {
            assertTrue("expected trivial: $t", isTrivialRecallQuery(t))
        }
    }

    @Test
    fun `recall carries a floor and the secondary arm bypasses it`() {
        // improve-10 M18 - source pins: the injection path enforces the floor and the
        // follow-up-message arm qualifies on its own strength.
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("const val RECALL_MIN_SIMILARITY = 0.33"))
        assertTrue(src.contains("minSimilarity = floor"))
        // R5.5: the floor follows the embedding model's similarity scale.
        assertEquals(MemoryRepository.RECALL_MIN_SIMILARITY, MemoryRepository.recallFloorFor(null), 1e-9)
        assertTrue(MemoryRepository.recallFloorFor("nomic-embed-text") < MemoryRepository.RECALL_MIN_SIMILARITY)
        assertTrue(src.contains("it.secondarySimilarity >= minSimilarity"))
    }

    @Test
    fun `the recall fetch is gated on the trivial guard`() {
        val src = java.io.File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("isTrivialRecallQuery(recallQuery)"))
    }

    // 2026-10-22 ten-lens L04-2 - the guard used to call anything <= 3 lowercase tokens an ack, so
    // these short, ordinary questions skipped recall while their capitalised twins did not.
    @Test
    fun `short lowercase content still runs recall`() {
        for (t in listOf(
            "my sister",
            "peanut allergy",
            "sister birthday",
            "baku trip",
            "coffee",
            "sarah",
            "my dog rex",
            "dentist",
        )) {
            assertFalse("expected non-trivial: $t", isTrivialRecallQuery(t))
        }
    }

    @Test
    fun `acks and interjections are still trivial`() {
        for (t in listOf("ok thanks", "got it", "hmm", "go on", "hi", "thanks a lot")) {
            assertTrue("expected trivial: $t", isTrivialRecallQuery(t))
        }
    }
}

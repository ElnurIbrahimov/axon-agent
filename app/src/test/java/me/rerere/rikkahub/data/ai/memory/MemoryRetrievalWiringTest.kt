package me.rerere.rikkahub.data.ai.memory

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C21b - retrieval-layer pins: the message-embedding skip key is model-aware and
 * the rebuild path actually clears the cache; recall signals are keyed + bounded; memory
 * recall has a serving cap and decodes blobs once; the prompt cost counts as_of decoration.
 */
class MemoryRetrievalWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `message embedding skip key is model-aware and the rebuild resets it`() {
        val svc = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/memory/MessageEmbeddingService.kt").readText().replace("\r\n", "\n")
        assertTrue(svc.contains("private fun modelHashKey(modelId: String, hashedText: String): String"))
        assertTrue(svc.contains("knownHashes[it.messageId] = modelHashKey(it.model, it.textHash)"))
        assertTrue(svc.contains("suspend fun resetAll()"))
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/MessageEmbeddingDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("model AS model"))
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("messageEmbeddingService.resetAll()"))
    }

    @Test
    fun `recall signals are keyed by conversation and bounded`() {
        val signals = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/memory/RecallSignals.kt").readText().replace("\r\n", "\n")
        assertTrue(signals.contains("MAX_CONVERSATIONS"))
        assertTrue(signals.contains("fun signalFor(conversationKey: String, id: Int)"))
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(loop.contains(".signalFor(recallSignalKey, memoryId)"))
    }

    @Test
    fun `memory recall decodes once and caps the serving scan`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("val decodedById = HashMap<Int, FloatArray>(entities.size)"))
        assertTrue(repo.contains("internal const val RECALL_SCAN_CAP = 2_000"))
        assertTrue(repo.contains("serving pinned + newest"))
    }

    @Test
    fun `prompt cost counts the as_of decoration`() {
        val gp = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationPrompts.kt").readText().replace("\r\n", "\n")
        assertTrue(gp.contains("private fun memoryPromptCostChars(\n    memory: AssistantMemory,"))
        assertTrue(gp.contains("if (memoryAgeSignalDate(memory, nowMs) != null) overhead += 24"))
    }

    // 2026-10-22 ten-lens L04-6 - the semantic arm used to rank the GLOBAL pool, keep 15, then
    // drop other assistants' rows, so a scoped search could lose its whole semantic half while
    // strong matches sat at rank 16. The scope belongs in the query, like the FTS arm.
    @Test
    fun `semantic search scopes the candidate pool when an assistant is given`() {
        val folder = File("src/main/java/me/rerere/rikkahub/data")
        val service = File(folder, "ai/memory/MessageEmbeddingService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("messageEmbeddingDao.sinceForAssistant("))
        assertTrue(service.contains("assistantId = assistantId"))
        val dao = File(folder, "db/dao/MessageEmbeddingDao.kt").readText().replace("\r\n", "\n")
        assertTrue("the scope is applied inside SQL", dao.contains("c.assistant_id = :assistantId"))
        assertTrue(dao.contains("suspend fun sinceForAssistant("))
    }
}

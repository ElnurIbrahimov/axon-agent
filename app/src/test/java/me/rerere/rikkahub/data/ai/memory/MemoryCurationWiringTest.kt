package me.rerere.rikkahub.data.ai.memory

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C21a - memory curation write-path pins: consolidation mirrors tags+links under
 * the write lock, deletes serialize through one lock-free primitive, blank profile saves
 * delete, and the conflict scan is tri-state (null != "no conflicts").
 */
class MemoryCurationWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `consolidation mirrors tags and links under the write lock`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        // One merge primitive serves the owner's Merge and the one-tap cleanup; behaviour in
        // MemorySemanticRepositoryTest (merge puts the removed row in the bin, tags join) and
        // MemoryConflictRevisionRobolectricTest (links reach the kept row before the delete).
        assertTrue(repo.contains("copyEntityLinks(fromId = remove.id, toId = keepId)"))
        assertTrue(repo.contains("setTags(keepId, currentTags + removedTags)"))
        assertTrue(repo.contains("deleteMemoryLocked(remove.id, reason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.MERGED)"))
    }

    @Test
    fun `deletes serialize through the write lock primitive`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("writeMutex.withLock { deleteMemoryLocked(id, scopeId) }"))
        assertTrue(
            "locked callers use the primitive",
            repo.contains("deleteMemoryLocked(sourceId, reason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.CONFLICT)"),
        )
    }

    @Test
    fun `blank profile saves delete the row`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("if (capped.isBlank())"))
        assertTrue(repo.contains("AssistantMemory? {"))
    }

    @Test
    fun `conflict scan is tri-state`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("List<SuspectedConflict>?"))
        assertTrue(repo.contains("embeddingService ?: return@withContext null"))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("_conflictScanFailed.value = result.isFailure || scan == null"))
    }

    @Test
    fun `assistant removal wipes the profile scope too`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/AssistantVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("MemoryRepository.profileScopeOf(assistant.id.toString())"))
    }
}

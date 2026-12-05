package me.rerere.rikkahub.data.repository

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.1.3 - multi-table memory mutations run in one database transaction.
 * The DataStore/DAO side is Android-bound, so the invariant is pinned at the source level
 * while the pure memory logic keeps its existing fake-DAO coverage.
 */
class MemoryWriteTransactionTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun repositorySource(): String = repoFile(
        "app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt",
    ).readText().replace("\r\n", "\n")

    @Test
    fun `the transaction helper wraps the real database and tolerates fake DAO tests`() {
        val source = repositorySource()
        assertTrue(
            "the repository takes the Room database (nullable for fake-DAO tests)",
            source.contains("private val database: AppDatabase? = null"),
        )
        assertTrue(
            "the helper opens one Room transaction when the database is wired",
            source.contains("if (database != null) database.withTransaction { block() } else block()"),
        )
    }

    @Test
    fun `addMemory checks duplicates and inserts inside one transaction`() {
        val addMemory = repositorySource()
            .substringAfter("suspend fun addMemory(")
            .substringBefore("suspend fun getMemoriesForInjectionSemantic(")
        // Lock first, then the transaction (D1, 2026-11-06: the reverse order deadlocked). The belief
        // write runs after the transaction, still under the lock (memory plan 1.4).
        assertTrue(addMemory.contains("return writeMutex.withLock {\n            val result = inWriteTransaction {"))
        val transactionBody = addMemory.substringAfter("inWriteTransaction {")
        val duplicateCheck = transactionBody.indexOf("findDuplicate(")
        val insert = transactionBody.indexOf("memoryDAO.insertMemory(")
        assertTrue("the duplicate check is inside the transaction", duplicateCheck in 0 until insert)
        assertTrue("the insert is inside the transaction", insert > 0)
    }

    @Test
    fun `resolveConflict commits content, tags, links, delete and revisions atomically`() {
        val resolve = repositorySource()
            .substringAfter("suspend fun resolveConflict(")
            .substringBefore("suspend fun deleteMemory(")
        assertTrue("the pair-resolution entry point starts with the survivor id", resolve.trimStart().startsWith("survivorId"))
        assertTrue(
            "the whole pair resolution is one transaction, taken under the write lock",
            resolve.contains("val resolvedPair = writeMutex.withLock {\n            val resolved = inWriteTransaction {"),
        )
        val transactionBody = resolve.substringAfter("inWriteTransaction {")
        val update = transactionBody.indexOf("updateContentLocked(survivorId, newContent")
        val tags = transactionBody.indexOf("setTags(survivorId, mergedTags)")
        val links = transactionBody.indexOf("copyEntityLinks(fromId = sourceId, toId = survivorId)")
        val delete = transactionBody.indexOf("deleteMemoryLocked(sourceId, reason = me.rerere.rikkahub.data.db.entity.MemoryTrashReason.CONFLICT)")
        // audit-2026-10-23 2.2 - the delete-preserving variant. The plain reassignRevisions
        // also moved the `delete` revision that deleteMemoryLocked just wrote (the loser's
        // final text) onto the survivor, where History offers Restore on every revision - one
        // tap resurrected the deleted fact. Pinned as the negative too, so a refactor back to
        // the plain variant fails here.
        val revisions = transactionBody.indexOf("memoryDAO.reassignNonDeleteRevisions(")
        assertTrue("content update is inside the transaction", update >= 0)
        assertTrue(tags > update)
        assertTrue(links > tags)
        assertTrue(delete > links)
        assertTrue(revisions > delete)
        assertTrue(
            "only non-delete revisions may be re-pointed at the survivor",
            !transactionBody.contains("memoryDAO.reassignRevisions("),
        )
    }

    @Test
    fun `production DI passes the database`() {
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/RepositoryModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("MemoryRepository(get(), get(), get())"))
    }
}

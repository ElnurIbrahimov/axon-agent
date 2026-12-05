package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D5-F2 - the "About the user" profile is a memory row under a reserved
 * `profile:<scope>` id. A bulk wipe queried only the pool id, so the profile survived and
 * every turn kept injecting facts the user had just deleted; the daily refresher refuses to
 * rebuild below its memory floor, so nothing ever replaced it.
 */
class MemoryWipeScopeTest {

    @Test
    fun `a wipe covers the pool and its reserved profile row`() {
        assertEquals(
            listOf("assistant-1", "profile:assistant-1"),
            memoryWipeScopes("assistant-1"),
        )
        assertEquals(
            listOf(MemoryRepository.GLOBAL_MEMORY_ID, "profile:" + MemoryRepository.GLOBAL_MEMORY_ID),
            memoryWipeScopes(MemoryRepository.GLOBAL_MEMORY_ID),
        )
    }

    @Test
    fun `the wipe implementation iterates the shared scope list`() {
        val source = java.io.File(
            "src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "deleteMemoriesOfAssistant must clear every scope from memoryWipeScopes",
            source.contains("for (scope in memoryWipeScopes(assistantId))"),
        )
    }
}

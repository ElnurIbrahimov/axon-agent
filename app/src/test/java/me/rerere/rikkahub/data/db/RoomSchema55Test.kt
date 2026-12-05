package me.rerere.rikkahub.data.db

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rooms (v55, audit/rooms P1) - `ConversationEntity.participants` / `room_mode` / `room_host_id`.
 *
 * Pinned here is what a migration run cannot show: both conversation mappers carry the three
 * columns (they live on ConversationRepository, which needs the whole database graph to build).
 * The columns and their defaults are checked after the real 54->55 hop by
 * MigrationChainRobolectricTest and after a stamped restore by ReconcilerStampedRestoreTest - the
 * defaults are what turn an old row into "not a room".
 */
class RoomSchema55Test {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from " + System.getProperty("user.dir"))
    }

    @Test
    fun `both conversation mappers carry the three columns`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        val toEntity = repo.substringAfter("fun conversationToConversationEntity")
            .substringBefore("fun conversationEntityToConversation")
        val toDomain = repo.substringAfter("fun conversationEntityToConversation")
            .substringBefore("fun getPinnedConversations")

        for (field in listOf("participants", "roomMode", "roomHostId")) {
            assertTrue("$field must be written by conversationToConversationEntity", toEntity.contains(field))
            assertTrue("$field must be read by conversationEntityToConversation", toDomain.contains(field))
        }
    }
}

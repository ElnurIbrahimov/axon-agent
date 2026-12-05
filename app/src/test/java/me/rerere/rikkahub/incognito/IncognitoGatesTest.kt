package me.rerere.rikkahub.incognito

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M39 - incognito conversations: schema, mappers and every fan-out gate. */
class IncognitoGatesTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `schema and mappers carry the ephemeral flag`() {
        val entity = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/entity/ConversationEntity.kt").readText().replace("\r\n", "\n")
        assertTrue(entity.contains("@ColumnInfo(\"is_ephemeral\", defaultValue = \"0\")"))
        val db = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt").readText().replace("\r\n", "\n")
        // deep-20 C36 - no exact `version =` pin here: the literal rotted at the C20b bump
        // (v53); the current version is checked on a real database by
        // MigrationChainRobolectricTest.
        assertTrue(db.contains("AutoMigration(from = 49, to = 50)"))
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("isEphemeral = conversationEntity.isEphemeral"))
        assertTrue(repo.contains("isEphemeral = conversation.isEphemeral"))
    }

    @Test
    fun `the toggle and the marker are wired`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun setConversationEphemeral"))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawerVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun setEphemeral("))
        val list = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ConversationList.kt").readText().replace("\r\n", "\n")
        assertTrue(list.contains("onToggleEphemeral"))
        assertTrue(list.contains("incognito_exit"))
        val drawer = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatDrawer.kt").readText().replace("\r\n", "\n")
        assertTrue(drawer.contains("drawerVm.setEphemeral(conv.id"))
    }

    @Test
    fun `the drawer's rows know which chats are incognito`() {
        // The rows are a light projection without the flag: the menu always said "Make incognito",
        // a second tap silently turned incognito off, and its delete promised Recently deleted.
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ConversationDAO.kt").readText().replace("\r\n", "\n")
        val light = dao.split("@Query(").drop(1).filter { it.contains("LightConversationEntity>") }
        assertTrue("every light row query: ${light.size}", light.size >= 8)
        light.forEach { query -> assertTrue(query.substringBefore("\n"), query.contains("is_ephemeral as isEphemeral")) }
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        val row = repo.substringAfter("data class LightConversationEntity(").substringBefore("\n)")
        assertTrue(row.contains("val isEphemeral: Boolean"))
        val mapper = repo.substringAfter("private fun conversationSummaryToConversation(").substringBefore("\n    }\n")
        assertTrue(mapper.contains("isEphemeral = entity.isEphemeral"))
    }

    @Test
    fun `every fan-out surface is gated`() {
        val aux = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("value.isEphemeral) return"))

        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("if (!conversation.value.isEphemeral) {"))
        assertTrue(vm.contains("!conversation.value.isEphemeral"))

        val ctrl = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(ctrl.contains("notification_ephemeral_ready"))

        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(backup.contains("stripEphemeral(context, snapshot)"))
        // Audit 2026-10-18 P0.4 - the scrub must not be swallowed: a failed strip has to
        // abort the archive instead of shipping an unscrubbed snapshot.
        assertFalse(
            "BackupManager must not runCatching the ephemeral strip again",
            backup.contains("runCatching { DatabaseBackup.stripEphemeral"),
        )
        val dbb = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/DatabaseBackup.kt").readText().replace("\r\n", "\n")
        assertTrue(dbb.contains("EPHEMERAL_SCRUB_TARGETS"))
        assertTrue(dbb.contains("\"message_node\", \"conversation_id\""))
        // Fail-closed proof after the deletes.
        assertTrue(dbb.contains("ephemeral archive scrub left"))
    }
    @Test
    fun `read surfaces exclude incognito (deep-20 C06)`() {
        val fts = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/fts/MessageFtsManager.kt").readText().replace("\r\n", "\n")
        assertTrue(fts.contains("ephemeral.is_ephemeral = 1"))

        val embedDao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/MessageEmbeddingDao.kt").readText().replace("\r\n", "\n")
        assertTrue(
            embedDao.contains(
                "conversation_id NOT IN (SELECT id FROM conversationentity WHERE is_ephemeral = 1)"
            )
        )

        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("if (conversation.isEphemeral) {"))

        val routes = repoFile("app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(routes.contains(".filter { !it.isEphemeral }"))
        assertTrue(routes.contains("if (conversation.isEphemeral) throw NotFoundException"))
    }

    // deep-20 C07 - the archive strip (favorites, compaction, the manifest index) is behaviour-tested:
    // EphemeralScrubRobolectricTest and ManifestConversationIndexTest.

    @Test
    fun `live-update notice and reply cancel honor privacy (deep-20 C10)`() {
        val ctrl = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        val live = ctrl.substringAfter("internal fun sendLiveUpdateNotification")
            .substringBefore("private fun determineNotificationContent")
        assertTrue("live-update must honor incognito", live.contains("isEphemeral"))
        assertTrue("live-update must set the public version", live.contains("publicContent"))
        assertTrue(
            "the reply action must stamp the cancel extra",
            ctrl.contains("ChatNotificationActionReceiver.EXTRA_NOTIFICATION_ID"),
        )
    }

    // 2026-10-22 ten-lens L07-P6 - the chat top bar reads this at stream cadence; asReversed()
    // plus map() allocated a reversed view and a copy of every node's wrapper per frame.
    @Test
    fun `the context-meter token scan does not copy the node list`() {
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatSizeChecker.kt").readText().replace("\r\n", "\n")
        assertFalse("asReversed allocates a view", source.contains(".asReversed()"))
        assertTrue(source.contains("for (index in nodes.indices.reversed())"))
    }
}

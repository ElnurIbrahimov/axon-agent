package me.rerere.rikkahub.data.sync

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure coverage for [previewOf] plus wiring pins for the restore-preview dialog:
 * the VM inspects archives through the shared [BackupBrowser], and the confirm
 * dialog renders the counts before anything is staged.
 */
class RestorePreviewTest {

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

    private fun info(
        conversations: List<BackupBrowser.ConversationItem>,
        assistants: List<BackupBrowser.AssistantItem>,
        hasDatabase: Boolean = true,
    ) = BackupBrowser.ArchiveInfo(
        createdAtEpochMs = 42L,
        hasDatabase = hasDatabase,
        manifest = null,
        conversations = conversations,
        assistants = assistants,
    )

    @Test
    fun `counts new versus existing rows`() {
        val preview = previewOf(
            info(
                conversations = listOf(
                    BackupBrowser.ConversationItem("a", "A", "as", 1L, 3, exists = false),
                    BackupBrowser.ConversationItem("b", "B", "as", 2L, 5, exists = true),
                    BackupBrowser.ConversationItem("c", "C", "as", 3L, 1, exists = false),
                ),
                assistants = listOf(
                    BackupBrowser.AssistantItem("x", "X", exists = true),
                    BackupBrowser.AssistantItem("y", "Y", exists = false),
                ),
                hasDatabase = false,
            )
        )
        assertEquals(42L, preview.createdAtEpochMs)
        assertFalse(preview.hasDatabase)
        assertEquals(3, preview.conversationsTotal)
        assertEquals(2, preview.conversationsNew)
        assertEquals(2, preview.assistantsTotal)
        assertEquals(1, preview.assistantsNew)
    }

    @Test
    fun `the browser's summary counts what it read when the manifest has no counts`() {
        // A "Before update" copy: its manifest says 0 chats, its database holds two.
        val archive = BackupBrowser.ArchiveInfo(
            createdAtEpochMs = 42L,
            hasDatabase = true,
            manifest = BackupManifest(includesDatabase = true, includesFiles = true),
            conversations = listOf(
                BackupBrowser.ConversationItem("a", "A", "as", 1L, 1, exists = true),
                BackupBrowser.ConversationItem("b", "B", "as", 2L, 4, exists = true),
            ),
            assistants = listOf(BackupBrowser.AssistantItem("x", "X", exists = true)),
        )
        val included = includedOf(archive)!!
        assertEquals(2, included.conversations)
        assertEquals(1, included.assistants)
        assertTrue(included.files)
        assertFalse(included.credentials)
        // The same numbers as the restore preview and the list below it.
        assertEquals(previewOf(archive).conversationsTotal, included.conversations)
        assertEquals(previewOf(archive).assistantsTotal, included.assistants)
    }

    @Test
    fun `empty archive yields zero counts`() {
        val preview = previewOf(info(conversations = emptyList(), assistants = emptyList()))
        assertEquals(0, preview.conversationsTotal)
        assertEquals(0, preview.conversationsNew)
        assertEquals(0, preview.assistantsTotal)
        assertEquals(0, preview.assistantsNew)
        assertTrue(preview.hasDatabase)
    }

    @Test
    fun `dialog flow inspects before staging`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/BackupVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("suspend fun previewSnapshot(file: File, typed: String? = null): RestorePreview"))
        assertTrue(vm.contains("previewOf(backupBrowser.inspect(it))"))
        val tab = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt").readText().replace("\r\n", "\n")
        assertTrue(tab.contains("vm.previewSnapshot(snapshot, typed)"))
        // A picked encrypted archive whose preview fails shows the error; it is never restored
        // without the confirm (a passing Keystore hiccup must not stage an unconfirmed restore).
        val picked = tab.indexOf("vm.previewSnapshot(tempFile, restorePassphrase.takeIf { it.isNotBlank() })")
        val encrypted = tab.indexOf("BackupCipher.isEncrypted(tempFile)", picked)
        val stop = tab.indexOf("throw e", encrypted)
        val unconfirmed = tab.indexOf("restoreLocal(tempFile,", picked)
        assertTrue("the picked file is previewed first", picked >= 0)
        assertTrue("an encrypted one that fails stops before any restore", encrypted > picked && stop in (encrypted + 1) until unconfirmed)
        assertTrue(tab.contains("R.string.backup_restore_preview_conversations"))
        assertTrue(tab.contains("RestorePreviewLines"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf(
                "backup_restore_preview_title",
                "backup_restore_preview_conversations",
                "backup_restore_preview_assistants",
                "backup_restore_preview_created",
                "backup_restore_preview_no_database",
            )) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

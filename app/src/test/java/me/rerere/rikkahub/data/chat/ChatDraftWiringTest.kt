package me.rerere.rikkahub.data.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Draft round - source pins for the fragile wiring: restore guard, debounced save that
 * skips edit buffers, the onCleared flush, DI registration, and the backup allowlist.
 */
class ChatDraftWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `chat vm restores, debounces, skips edits, and flushes on clear`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("draftStore.getDraft(_conversationId.toString())"))
        assertTrue(vm.contains("inputState.setMessageText(draft.text)"))
        // improve-10 M24 - the restore also raises the "Draft restored" signal.
        assertTrue(vm.contains("_draftRestored.value = true"))
        assertTrue(vm.contains(".debounce(DRAFT_SAVE_DEBOUNCE_MS)"))
        // improve-10 M39 - the debounce save also skips incognito conversations.
        assertTrue(vm.contains("if (!inputState.isEditing() && !conversation.value.isEphemeral) {"))
        assertTrue(vm.contains("draftStore.save(_conversationId.toString(), text, parts)"))
        assertTrue(vm.contains("runCatching { draftStore.save(_conversationId.toString(), text, parts) }"))
    }

    @Test
    fun `draft store is registered, constructed, and backed up`() {
        val di = repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(di.contains("ChatDraftStore(get())"))

        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/ViewModelModule.kt").readText().replace("\r\n", "\n")
        assertTrue(module.contains("draftStore = get(),"))

        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(backup.contains("\"chat_drafts\","))
    }
}

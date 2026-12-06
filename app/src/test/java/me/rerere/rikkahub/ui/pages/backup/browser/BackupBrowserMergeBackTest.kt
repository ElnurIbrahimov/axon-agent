package me.rerere.rikkahub.ui.pages.backup.browser

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.sync.BackupBrowser
import me.rerere.rikkahub.utils.UiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pressing Back during a backup merge: the page's view model is cleared while a chat is being
 * written. The merge still finishes that chat together with its files, the browse copy of the
 * archive stays until the merge no longer reads it, and the page says a merge is still finishing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupBrowserMergeBackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * An archive holding one chat. Merging it writes the chat, then copies its files out of the
     * archive; a held archive stops between the two until [release], the moment he presses Back.
     */
    private class FakeArchive(
        private val chat: String,
        private val title: String,
        val log: MutableList<String>,
        held: Boolean,
    ) : BrowserSource {
        private val gate = CompletableDeferred<Unit>().apply { if (!held) complete(Unit) }

        fun release() {
            gate.complete(Unit)
        }

        override suspend fun inspect(archive: File, trustedCopy: Boolean): BackupBrowser.ArchiveInfo =
            BackupBrowser.ArchiveInfo(
                createdAtEpochMs = 1_000L,
                hasDatabase = true,
                manifest = null,
                conversations = listOf(
                    BackupBrowser.ConversationItem(
                        id = chat,
                        title = title,
                        assistantId = "assistant-1",
                        updateAt = 1_000L,
                        messageCount = 2,
                        exists = false,
                    ),
                ),
                assistants = emptyList(),
            )

        override suspend fun merge(
            archive: File,
            conversationIds: Set<String>,
            assistantIds: Set<String>,
            trustedCopy: Boolean,
            setAsideFolder: String,
        ): BrowserImportResult {
            for (id in conversationIds) {
                log += "chat $id"
                gate.await()
                // The files are read out of the archive, so it has to still be there.
                check(archive.isFile) { "the archive was gone before $id had its files" }
                log += "files $id"
            }
            return BrowserImportResult(
                conversationsImported = conversationIds.size,
                conversationsSkipped = 0,
                conversationsFailed = 0,
                assistantsImported = 0,
            )
        }
    }

    private class Page(val store: ViewModelStore, val vm: BackupBrowserVM) {
        /** He presses Back: the page leaves and its view model is cleared. */
        fun back() = store.clear()
    }

    private val pages = mutableListOf<Page>()
    private val archives = mutableListOf<FakeArchive>()

    private fun openPage(archivePath: String, source: FakeArchive): Page {
        archives += source
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            viewModelFactory { initializer { BackupBrowserVM(path = archivePath, source = source) } },
        )[BackupBrowserVM::class.java]
        waitUntil { vm.state.value is UiState.Success }
        return Page(store, vm).also { pages += it }
    }

    @After
    fun tearDown() {
        // A merge left waiting would hold the one-at-a-time lock for the next test.
        archives.forEach { it.release() }
        pages.forEach { it.store.clear() }
        waitUntil { pages.none { it.vm.importing.value } }
    }

    @Test
    fun `Back in the middle of a merge lets the chat finish with its files, and the copy goes after`() {
        val archive = tmp.newFile("temp_browse_sam.zip")
        val source = FakeArchive("chat-sam", "Trip with Sam", CopyOnWriteArrayList(), held = true)
        val page = openPage(archive.path, source)
        page.vm.toggleConversation("chat-sam")
        page.vm.importSelected()
        waitUntil { source.log.isNotEmpty() }
        assertTrue(page.vm.importing.value)
        assertTrue("the page says a merge is still finishing", page.vm.mergeFinishing.value)

        page.back()

        assertTrue("the copy stays while the merge still reads it", archive.exists())
        source.release()
        waitUntil { !page.vm.importing.value }

        assertEquals("the chat came with its files", listOf("chat chat-sam", "files chat-sam"), source.log.toList())
        assertFalse("the copy goes once the merge is done", archive.exists())
        assertFalse(page.vm.mergeFinishing.value)
    }

    @Test
    fun `a page opened while an earlier merge finishes says so, and its own merge waits its turn`() {
        val log = CopyOnWriteArrayList<String>()
        val first = FakeArchive("chat-sam", "Trip with Sam", log, held = true)
        val firstArchive = tmp.newFile("temp_browse_sam.zip")
        val firstPage = openPage(firstArchive.path, first)
        firstPage.vm.toggleConversation("chat-sam")
        firstPage.vm.importSelected()
        waitUntil { log.isNotEmpty() }
        firstPage.back()

        val second = FakeArchive("chat-dana", "Recipes from Dana", log, held = false)
        val secondPage = openPage(tmp.newFile("temp_browse_dana.zip").path, second)
        assertTrue("the new page says a merge is still finishing", secondPage.vm.mergeFinishing.value)
        secondPage.vm.toggleConversation("chat-dana")
        secondPage.vm.importSelected()
        waitUntil { secondPage.vm.importing.value }
        assertEquals("it waits for the earlier merge", listOf("chat chat-sam"), log.toList())

        first.release()
        waitUntil { !secondPage.vm.importing.value }

        assertEquals(
            listOf("chat chat-sam", "files chat-sam", "chat chat-dana", "files chat-dana"),
            log.toList(),
        )
        assertEquals(1, secondPage.vm.result.value?.conversationsImported)
        assertFalse("the earlier page's copy went when its merge ended", firstArchive.exists())
        assertFalse(secondPage.vm.mergeFinishing.value)
    }

    @Test
    fun `a merge with the page open reports its result, and the copy goes when he leaves`() {
        val archive = tmp.newFile("temp_browse_leonie.zip")
        val source = FakeArchive("chat-leonie", "Notes for Leonie", CopyOnWriteArrayList(), held = false)
        val page = openPage(archive.path, source)
        page.vm.toggleConversation("chat-leonie")
        page.vm.importSelected()
        waitUntil { page.vm.result.value != null && !page.vm.importing.value }

        assertEquals(1, page.vm.result.value?.conversationsImported)
        assertTrue(page.vm.selectedConversations.value.isEmpty())
        assertTrue("the open page still reads it", archive.exists())

        page.back()

        assertFalse(archive.exists())
    }

    // Returns as soon as the condition holds; the deadline only bounds a real failure.
    private fun waitUntil(condition: () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}

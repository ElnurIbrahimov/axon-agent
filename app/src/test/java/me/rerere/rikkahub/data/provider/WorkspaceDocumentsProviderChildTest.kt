package me.rerere.rikkahub.data.provider

import android.app.Application
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceManager
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The system asks [WorkspaceDocumentsProvider.isChildDocument] before an app holding a tree grant
 * on one workspace folder may open a document. A string compare let `..` reach a sibling folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceDocumentsProviderChildTest {

    private lateinit var base: File
    private val root = "ws-root-1"

    private class OneWorkspaceDao(private val ws: WorkspaceEntity) : WorkspaceDAO {
        override fun listFlow(): Flow<List<WorkspaceEntity>> = flowOf(listOf(ws))
        override suspend fun getById(id: String) = ws.takeIf { it.id == id }
        override suspend fun upsert(workspace: WorkspaceEntity) = Unit
        override suspend fun getAll() = listOf(ws)
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun deleteById(id: String) = 0
        override suspend fun setToolApprovals(id: String, json: String, updatedAt: Long) = 0
    }

    @Before
    fun setUp() {
        base = Files.createTempDirectory("ws-docs-").toFile()
        val manager = WorkspaceManager(base)
        manager.ensureWorkspace(root)
        val files = manager.filesDir(root)
        File(files, "A").mkdirs()
        File(files, "A/inner").mkdirs()
        File(files, "A/inner/note.md").writeText("mine")
        File(files, "B").mkdirs()
        File(files, "B/secret.md").writeText("not yours")
        val dao = OneWorkspaceDao(WorkspaceEntity(id = "w1", name = "Work", root = root, createdAt = 1L, updatedAt = 1L))
        startKoin {
            modules(module {
                single { manager }
                single<WorkspaceDAO> { dao }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        base.deleteRecursively()
    }

    @Test
    fun `a dot-dot path out of the granted folder is not its child`() {
        val provider = WorkspaceDocumentsProvider()
        assertFalse(provider.isChildDocument("ws/$root/A", "ws/$root/A/../B/secret.md"))
        assertFalse(provider.isChildDocument("ws/$root/A", "ws/$root/A/inner/../../B/secret.md"))
        // A folder whose name only starts like the granted one is a sibling too.
        File(WorkspaceManager(base).filesDir(root), "AB").mkdirs()
        assertFalse(provider.isChildDocument("ws/$root/A", "ws/$root/AB"))
    }

    @Test
    fun `real children still are`() {
        val provider = WorkspaceDocumentsProvider()
        assertTrue(provider.isChildDocument("ws/$root/A", "ws/$root/A/inner/note.md"))
        assertTrue(provider.isChildDocument("ws/$root/A", "ws/$root/A/inner/../inner/note.md"))
        assertTrue(provider.isChildDocument("ws/$root/A", "ws/$root/A"))
        assertTrue(provider.isChildDocument("ws/$root", "ws/$root/B/secret.md"))
        assertTrue(provider.isChildDocument("root", "ws/$root/B/secret.md"))
    }

    @Test
    fun `an id that escapes the workspace is not a child of anything in it`() {
        val provider = WorkspaceDocumentsProvider()
        assertFalse(provider.isChildDocument("ws/$root", "ws/$root/../../outside.txt"))
    }
}

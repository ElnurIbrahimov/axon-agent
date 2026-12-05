package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 2.8 - the per-tool approval overrides live in a JSON column, so setting one
 * entry is a read-modify-write. WorkspaceRepository did it as getById + upsert(whole row): a
 * rename or shell-compatibility toggle landing in between was reverted, and a second toggle
 * could lose the first - a just-set `needsApproval=true` reverting to the default silently
 * un-gates a workspace write. The write is now transactional and column-scoped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceApprovalMergeRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun workspace(name: String = "Work", approvals: String = "{}") = WorkspaceEntity(
        id = "ws-1",
        name = name,
        root = "/data/ws",
        createdAt = 1L,
        updatedAt = 1L,
        toolApprovals = approvals,
    )

    @Test
    fun `a tool-approval write does not revert a rename`() = runBlocking<Unit> {
        val dao = db.workspaceDao()
        dao.upsert(workspace())
        // The rename lands before the approval write reads.
        dao.upsert(workspace(name = "Renamed"))

        dao.mergeToolApproval("ws-1", "write_file", needsApproval = true, updatedAt = 5L)

        val after = dao.getById("ws-1")!!
        assertEquals("the rename must survive", "Renamed", after.name)
        assertTrue(after.toolApprovalOverrides()["write_file"] == true)
    }

    @Test
    fun `two toggles in a row both persist`() = runBlocking<Unit> {
        val dao = db.workspaceDao()
        dao.upsert(workspace())

        dao.mergeToolApproval("ws-1", "write_file", needsApproval = true, updatedAt = 5L)
        dao.mergeToolApproval("ws-1", "edit_file", needsApproval = false, updatedAt = 6L)

        val overrides = dao.getById("ws-1")!!.toolApprovalOverrides()
        assertEquals(true, overrides["write_file"])
        assertEquals(false, overrides["edit_file"])
    }

    @Test
    fun `a stale full-row upsert does revert the rename - why the write is column-scoped`() =
        runBlocking<Unit> {
            // Reproduces the OLD implementation: read the row, then upsert the whole copy.
            // Pinned so a refactor back to upsert(workspace.copy(...)) fails here.
            val dao = db.workspaceDao()
            val snapshot = workspace()
            dao.upsert(snapshot)
            dao.upsert(workspace(name = "Renamed")) // concurrent edit

            dao.upsert(snapshot.copy(toolApprovals = """{"write_file":true}"""))

            val after = dao.getById("ws-1")!!
            assertEquals("the old whole-row write reverted the rename", "Work", after.name)
            assertFalse(after.toolApprovalOverrides()["edit_file"] ?: false)
        }
}

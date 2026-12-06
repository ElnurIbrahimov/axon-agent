package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.pages.extensions.workspace.workspaceRootfsReady
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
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
 * A process death during a rootfs install left the workspace INSTALLING for good (a spinner,
 * and every workspace tool hidden behind READY), and a failed reinstall marked a working
 * rootfs BROKEN although the installer extracts to staging first. The start-up check and the
 * install's failure path now read the state from the rootfs on disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceIntegrityRobolectricTest {

    private lateinit var db: AppDatabase
    private lateinit var baseDir: File
    private lateinit var manager: WorkspaceManager
    private lateinit var repository: WorkspaceRepository

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        baseDir = Files.createTempDirectory("workspace-integrity").toFile()
        manager = WorkspaceManager(baseDir)
        // These paths never read settings; a stopped scope keeps the store from collecting.
        val settings = SettingsStore(context = app, scope = AppScope().also { it.cancel() })
        repository = WorkspaceRepository(db.workspaceDao(), manager, RootfsInstaller(manager), settings)
    }

    @After
    fun tearDown() {
        db.close()
        baseDir.deleteRecursively()
    }

    private suspend fun workspace(status: WorkspaceShellStatus, withRootfs: Boolean): String {
        val root = "ws-${status.name.lowercase()}-$withRootfs"
        manager.ensureWorkspace(root)
        if (withRootfs) {
            val bin = File(manager.linuxDir(root), "bin").apply { mkdirs() }
            File(bin, "sh").writeText("#!")
            File(bin, "bash").writeText("#!")
        }
        db.workspaceDao().upsert(
            WorkspaceEntity(id = root, name = root, root = root, shellStatus = status.name, createdAt = 1L, updatedAt = 1L),
        )
        return root
    }

    private suspend fun statusOf(id: String) = db.workspaceDao().getById(id)!!.shellStatus

    @Test
    fun `an install the app died in comes back ready when the rootfs is there`() = runBlocking<Unit> {
        val installing = workspace(WorkspaceShellStatus.INSTALLING, withRootfs = true)
        val broken = workspace(WorkspaceShellStatus.BROKEN, withRootfs = true)
        val empty = workspace(WorkspaceShellStatus.INSTALLING, withRootfs = false)

        repository.checkIntegrity()

        assertEquals(WorkspaceShellStatus.READY.name, statusOf(installing))
        assertEquals(WorkspaceShellStatus.READY.name, statusOf(broken))
        assertEquals("no rootfs: back to the install button", WorkspaceShellStatus.DISABLED.name, statusOf(empty))
    }

    @Test
    fun `a failed reinstall keeps a working rootfs ready`() = runBlocking<Unit> {
        val ready = workspace(WorkspaceShellStatus.READY, withRootfs = true)
        val fresh = workspace(WorkspaceShellStatus.DISABLED, withRootfs = false)

        // A blank URL fails inside the installer before anything is downloaded.
        runCatching { repository.installRootfs(ready, url = "") }
        runCatching { repository.installRootfs(fresh, url = "") }

        assertEquals(WorkspaceShellStatus.READY.name, statusOf(ready))
        assertEquals(WorkspaceShellStatus.BROKEN.name, statusOf(fresh))
    }

    @Test
    fun `a live install is not flipped`() = runBlocking<Unit> {
        // The start-up check can land while he is already reinstalling (Android restored the
        // workspace page and he tapped Install at once).
        val reinstall = workspace(WorkspaceShellStatus.READY, withRootfs = true)
        val first = workspace(WorkspaceShellStatus.DISABLED, withRootfs = false)
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            // Holds the two downloads' connections without answering, so both installs stay live;
            // a retried connection later is closed at once.
            val waiting = LinkedBlockingQueue<Socket>()
            thread(isDaemon = true) {
                var taken = 0
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    if (taken++ < 2) waiting.put(socket) else socket.close()
                }
            }
            val url = "http://127.0.0.1:${server.localPort}/rootfs.tar.gz"
            val installs = listOf(reinstall, first).map { id ->
                launch(Dispatchers.IO) { runCatching { repository.installRootfs(id, url) } }
            }
            val held = List(2) { waiting.poll(20, TimeUnit.SECONDS) }
            try {
                assertTrue("the downloads never connected", held.all { it != null })

                repository.checkIntegrity()

                assertEquals("a reinstall in progress stays installing", WorkspaceShellStatus.INSTALLING.name, statusOf(reinstall))
                assertEquals("a first install in progress stays installing", WorkspaceShellStatus.INSTALLING.name, statusOf(first))
            } finally {
                held.forEach { it?.close() }
                installs.joinAll()
            }
        }
    }

    @Test
    fun `the terminal reads ready by the same check as the tools`() {
        // The terminal execs /bin/bash; it used to open on a rootfs with sh alone.
        val app = RuntimeEnvironment.getApplication()
        val bin = File(app.filesDir, "workspaces/term/linux/bin").apply { mkdirs() }
        File(bin, "sh").writeText("#!")
        assertFalse("sh alone cannot run the terminal's /bin/bash", workspaceRootfsReady(app, "term"))

        File(bin, "bash").writeText("#!")
        assertTrue(workspaceRootfsReady(app, "term"))
    }

    @Test
    fun `deleting a folder that is already gone shows no partial-delete error`() = runBlocking<Unit> {
        // A stale row (the agent's shell removed the folder) made delete return false, and the
        // page said "Some files could not be deleted" for a folder that was no longer there.
        val id = workspace(WorkspaceShellStatus.READY, withRootfs = false)
        val build = File(manager.filesDir(id), "build").apply { mkdirs() }
        val vm = me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailVM(
            id,
            repository,
            me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager(
                RuntimeEnvironment.getApplication(),
                AppScope(),
            ),
        )
        fun settle(done: (me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailState) -> Boolean) {
            val until = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < until) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (done(vm.state.value)) return
                Thread.sleep(5)
            }
            throw AssertionError("never settled: ${vm.state.value}")
        }
        settle { state -> state.entries.any { it.name == "build" } }
        val entry = vm.state.value.entries.first { it.name == "build" }

        build.deleteRecursively()
        vm.delete(entry)
        settle { state -> !state.loading && state.entries.none { it.name == "build" } }

        org.junit.Assert.assertNull(vm.state.value.errorRes)
    }
}

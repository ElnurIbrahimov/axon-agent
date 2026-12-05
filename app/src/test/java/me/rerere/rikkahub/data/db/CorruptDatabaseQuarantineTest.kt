package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.salvageBrowserOpen
import me.rerere.rikkahub.setAsideNoticeShows
import me.rerere.rikkahub.data.sync.BACKUP_MANIFEST_ENTRY
import me.rerere.rikkahub.data.sync.BackupManifest
import me.rerere.rikkahub.data.sync.DatabaseBackup
import me.rerere.rikkahub.data.sync.pruneStaleTempArchives
import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.zip.ZipFile

/**
 * SQLite reporting the chat database damaged used to delete it (the library default) and Room
 * started an empty one. Now the file and its -wal / -shm move aside, nothing is deleted, and a
 * note is left so the next launch tells the owner to restore a backup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CorruptDatabaseQuarantineTest {

    private companion object {
        const val FTS_DAMAGE = "malformed inverted index for FTS5 table main.message_fts"
        const val PAGE_DAMAGE = "*** in database main ***\nTree 7 page 7: btreeInitPage() returns error code 11"
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private fun liveDatabase(folder: String = "databases"): Triple<File, File, File> {
        val databases = tmp.newFolder(folder)
        val db = File(databases, "rikka_hub").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val wal = File(databases, "rikka_hub-wal").apply { writeBytes(byteArrayOf(4, 5)) }
        val shm = File(databases, "rikka_hub-shm").apply { writeBytes(byteArrayOf(6)) }
        return Triple(db, wal, shm)
    }

    /** A database handle that only knows its path and whether it was closed. */
    private fun handle(path: String, closed: MutableList<Boolean>, open: Boolean = true): SupportSQLiteDatabase =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, _ ->
            when (method.name) {
                "getPath" -> path
                "isOpen" -> open
                "close" -> {
                    closed += true
                    null
                }
                else -> null
            }
        } as SupportSQLiteDatabase

    private class RecordingCallback(val calls: MutableList<String>) : SupportSQLiteOpenHelper.Callback(7) {
        override fun onCreate(db: SupportSQLiteDatabase) {
            calls += "create"
        }

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
            calls += "upgrade"
        }

        override fun onCorruption(db: SupportSQLiteDatabase) {
            calls += "corruption"
        }
    }

    @Test
    fun `the database and its wal and shm are moved aside, not deleted`() {
        val (db, wal, shm) = liveDatabase()
        val root = File(tmp.root, "corrupt-db")

        val folder = CorruptDatabaseQuarantine.quarantine(db, root, nowMs = 1_000L)

        assertNotNull(folder)
        assertFalse(db.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(folder, "rikka_hub").readBytes())
        assertArrayEquals(byteArrayOf(4, 5), File(folder, "rikka_hub-wal").readBytes())
        assertArrayEquals(byteArrayOf(6), File(folder, "rikka_hub-shm").readBytes())
        assertEquals(folder!!.name, CorruptDatabaseQuarantine.pendingNotice(root))
    }

    @Test
    fun `a second damage at the same moment never lands on the first copy`() {
        val (db, _, _) = liveDatabase()
        val root = File(tmp.root, "corrupt-db")
        val first = CorruptDatabaseQuarantine.quarantine(db, root, nowMs = 5_000L)!!
        db.writeBytes(byteArrayOf(9))

        val second = CorruptDatabaseQuarantine.quarantine(db, root, nowMs = 5_000L)!!

        assertNotEquals(first.path, second.path)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(first, "rikka_hub").readBytes())
        assertArrayEquals(byteArrayOf(9), File(second, "rikka_hub").readBytes())
    }

    @Test
    fun `nothing to move leaves no note`() {
        val root = File(tmp.root, "corrupt-db")
        assertNull(CorruptDatabaseQuarantine.quarantine(File(tmp.root, "missing"), root))
        assertNull(CorruptDatabaseQuarantine.pendingNotice(root))
    }

    @Test
    fun `the corruption callback closes and moves the file and never runs the deleting default`() {
        val (db, wal, _) = liveDatabase()
        val root = File(tmp.root, "corrupt-db")
        val calls = mutableListOf<String>()
        val closed = mutableListOf<Boolean>()
        val callback = QuarantiningCallback(RecordingCallback(calls), root)

        callback.onCorruption(handle(db.path, closed))

        assertEquals(listOf(true), closed)
        assertTrue("the delegate's (deleting) onCorruption must not run", calls.isEmpty())
        assertFalse(db.exists())
        assertFalse(wal.exists())
        val folder = File(root, CorruptDatabaseQuarantine.pendingNotice(root)!!)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(folder, "rikka_hub").readBytes())
    }

    @Test
    fun `only damage named in the search index counts as the search index alone`() {
        assertFalse(CorruptDatabaseQuarantine.onlySearchIndexHurt(emptyList()))
        assertTrue(CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf("ok")))
        assertTrue(CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf("OK")))
        assertTrue(CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf(FTS_DAMAGE)))
        assertTrue(
            CorruptDatabaseQuarantine.onlySearchIndexHurt(
                listOf("unable to validate the inverted index for FTS5 table main.message_fts: database disk image is malformed"),
            ),
        )
        assertFalse(CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf(FTS_DAMAGE, PAGE_DAMAGE)))
        assertFalse(CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf(PAGE_DAMAGE)))
        assertFalse(
            CorruptDatabaseQuarantine.onlySearchIndexHurt(listOf("row 12 missing from index index_message_node_conversation_id")),
        )
    }

    @Test
    fun `a search index repair mark lasts ten minutes`() {
        val root = File(tmp.root, "corrupt-db")
        assertFalse(CorruptDatabaseQuarantine.searchIndexRepairPending(root, nowMs = 0L))

        CorruptDatabaseQuarantine.markSearchIndexRepair(root, nowMs = 1_000L)

        assertTrue(CorruptDatabaseQuarantine.searchIndexRepairPending(root, nowMs = 1_000L + 9 * 60_000L))
        assertFalse(CorruptDatabaseQuarantine.searchIndexRepairPending(root, nowMs = 1_000L + 10 * 60_000L))
    }

    @Test
    fun `the callback sets nothing aside when the check says the index is all that is hurt`() {
        val (db, wal, shm) = liveDatabase()
        val root = File(tmp.root, "corrupt-db")
        val calls = mutableListOf<String>()
        val closed = mutableListOf<Boolean>()
        var checks = 0
        var repairs = 0
        CorruptDatabaseQuarantine.onSearchIndexDamaged = { repairs++ }
        try {
            val callback = QuarantiningCallback(RecordingCallback(calls), root, check = {
                checks++
                listOf(FTS_DAMAGE)
            })

            callback.onCorruption(handle(db.path, closed))
            // A second report while the repair is under way is not checked again, nor set aside.
            callback.onCorruption(handle(db.path, closed))

            assertTrue("the live database must stay open", closed.isEmpty())
            assertTrue("the delegate's (deleting) onCorruption must not run", calls.isEmpty())
            assertArrayEquals(byteArrayOf(1, 2, 3), db.readBytes())
            assertArrayEquals(byteArrayOf(4, 5), wal.readBytes())
            assertArrayEquals(byteArrayOf(6), shm.readBytes())
            assertNull(CorruptDatabaseQuarantine.pendingNotice(root))
            assertTrue(CorruptDatabaseQuarantine.searchIndexRepairPending(root))
            assertEquals(1, checks)
            assertEquals(2, repairs)
        } finally {
            CorruptDatabaseQuarantine.onSearchIndexDamaged = null
        }
    }

    @Test
    fun `real damage is still set aside`() {
        val calls = mutableListOf<String>()
        var repairs = 0
        CorruptDatabaseQuarantine.onSearchIndexDamaged = { repairs++ }
        try {
            // Damage beyond the index, and a check that could not run, both move the file aside.
            listOf("mixed" to listOf(FTS_DAMAGE, PAGE_DAMAGE), "unchecked" to null).forEach { (name, lines) ->
                val (db, wal, _) = liveDatabase(name)
                val root = File(tmp.root, "corrupt-db-$name")
                val closed = mutableListOf<Boolean>()
                val callback = QuarantiningCallback(RecordingCallback(calls), root, check = { lines })

                callback.onCorruption(handle(db.path, closed))

                assertEquals(name, listOf(true), closed)
                assertFalse(name, db.exists())
                assertFalse(name, wal.exists())
                val folder = File(root, CorruptDatabaseQuarantine.pendingNotice(root)!!)
                assertArrayEquals(byteArrayOf(1, 2, 3), File(folder, "rikka_hub").readBytes())
                assertFalse(name, CorruptDatabaseQuarantine.searchIndexRepairPending(root))
            }
            assertTrue(calls.isEmpty())
            assertEquals(0, repairs)
        } finally {
            CorruptDatabaseQuarantine.onSearchIndexDamaged = null
        }
    }

    @Test
    fun `a database that could not open is set aside even when the check blames the index`() {
        val (db, _, _) = liveDatabase()
        val root = File(tmp.root, "corrupt-db")
        val callback = QuarantiningCallback(RecordingCallback(mutableListOf()), root, check = { listOf(FTS_DAMAGE) })

        callback.onCorruption(handle(db.path, mutableListOf(), open = false))

        assertFalse(db.exists())
        assertNotNull(CorruptDatabaseQuarantine.pendingNotice(root))
    }

    @Test
    fun `the salvage archive carries the set-aside database under the archive name`() {
        val (db, _, _) = liveDatabase()
        val folder = CorruptDatabaseQuarantine.quarantine(db, File(tmp.root, "corrupt-db"), nowMs = 1_000L)!!
        val cache = tmp.newFolder("cache")

        val archive = CorruptDatabaseQuarantine.salvageArchive(folder, cache, nowMs = 42L)!!

        assertEquals(File(cache, "temp_browse_salvage_42.zip"), archive)
        ZipFile(archive).use { zip ->
            assertEquals(
                setOf(DatabaseBackup.ARCHIVE_DATABASE, DatabaseBackup.WAL, BACKUP_MANIFEST_ENTRY),
                zip.entries().asSequence().map { it.name }.toSet(),
            )
            assertArrayEquals(byteArrayOf(1, 2, 3), zip.getInputStream(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)).readBytes())
            assertArrayEquals(byteArrayOf(4, 5), zip.getInputStream(zip.getEntry(DatabaseBackup.WAL)).readBytes())
            val manifest = Json { ignoreUnknownKeys = true }.decodeFromString(
                BackupManifest.serializer(),
                zip.getInputStream(zip.getEntry(BACKUP_MANIFEST_ENTRY)).readBytes().decodeToString(),
            )
            assertTrue(manifest.includesDatabase)
            assertTrue("the browser must list the chats from the database itself", manifest.conversations.isEmpty())
        }
        assertArrayEquals("the set-aside copy stays as it was", byteArrayOf(1, 2, 3), File(folder, "rikka_hub").readBytes())
        assertEquals("a leftover is swept at the next launch", 1, pruneStaleTempArchives(cache))
        assertNull(CorruptDatabaseQuarantine.salvageArchive(tmp.newFolder("empty"), cache))
    }

    @Test
    fun `merge opens the damaged copy in the browser as a trusted copy`() {
        val route = SourcePin.text("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(
            SourcePin.contains(
                route,
                "data class BackupBrowser(val path: String, val salvage: Boolean = false, val setAsideFolder: String = \"\") : Screen",
            ),
        )
        assertTrue(SourcePin.contains(route, "CorruptDatabaseQuarantine.salvageArchive(this@RouteActivity, folder)"))
        assertTrue(
            SourcePin.contains(
                route,
                "stack.add(Screen.BackupBrowser(path = archive.absolutePath, salvage = true, setAsideFolder = folder))",
            ),
        )
        assertTrue(
            "the notice stays hidden over an open salvage browser",
            SourcePin.contains(route, "databaseSetAside.value?.takeIf { setAsideNoticeShows(navStack) }?.let { folder ->"),
        )
        val refresh = SourcePin.stripComments(route)
            .substringAfter("val salvageOpen = salvageBrowserOpen(navStack.orEmpty())")
            .substringBefore("databaseSetAside.value?.takeIf")
        assertTrue("leaving the salvage browser re-reads the notice", refresh.contains("LaunchedEffect(salvageOpen) {"))
        assertTrue(refresh.contains("if (!salvageOpen) {"))
        assertTrue(
            "from disk, not the name kept from the last resume",
            refresh.contains("databaseSetAside.value = withContext(Dispatchers.IO) {") &&
                refresh.contains("CorruptDatabaseQuarantine.pendingNotice(this@RouteActivity)"),
        )
        val merge = SourcePin.stripComments(route)
            .substringAfter("private fun mergeFromSetAside(folder: String)")
            .substringBefore("private fun disableNavigationBarContrast()")
        assertFalse("opening the copy must not end the notice, his only way back to it", merge.contains("clearNotice"))
        assertTrue("never a second salvage browser", merge.contains("if (salvageBrowserOpen(navStack.orEmpty())) return"))
        assertTrue("checked again once the zip exists", merge.contains("if (salvageBrowserOpen(stack)) {"))
        val browser = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/BackupBrowser.kt")
        assertTrue(
            "only a merge from the copy that brought chats back ends the notice",
            SourcePin.contains(browser, "if (trustedCopy && CorruptDatabaseQuarantine.mergeEndsNotice(imported, failed)) {"),
        )
        assertTrue(SourcePin.contains(browser, "CorruptDatabaseQuarantine.clearNoticeIfFor(context, setAsideFolder)"))
        val vm = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/browser/BackupBrowserVM.kt")
        assertTrue(SourcePin.contains(vm, "setAsideFolder = setAsideFolder,"))
        assertTrue("the integrity gate stays for every other archive", SourcePin.contains(browser, "if (!trustedCopy) {"))
        assertTrue(SourcePin.contains(browser, "require(backupDatabaseIntegrityOk(target))"))
        assertTrue("the staged WAL must sit where SQLite looks for it", SourcePin.contains(browser, "val wal = File(target.path + \"-wal\")"))
    }

    @Test
    fun `the search index repair also rebuilds every ordinary index once, and only there`() {
        // A damaged ordinary index passes the quick check as "ok" and keeps the database open; the
        // repair job (which runs only while a repair is noted, never on a normal start) re-indexes too.
        val app = SourcePin.stripComments(SourcePin.text("app/src/main/java/me/rerere/rikkahub/AxonApp.kt"))
        val job = app.substringAfter("private fun repairSearchIndexIfMarked() {").substringBefore("private fun rebuildMessageIndexAfterRestore()")
        val marked = job.indexOf("searchIndexRepairMarked(this)) return")
        val fts = job.indexOf("repairAndRebuildIndexes()")
        val reindex = job.indexOf("reindexAll()")
        assertTrue("noted, then the search index, then REINDEX: $marked $fts $reindex", marked in 0 until fts && fts < reindex)
        assertEquals("nothing else runs it", 1, app.split("reindexAll()").size - 1)
        val repo = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt")
        assertTrue(SourcePin.contains(repo, "database.openHelper.writableDatabase.execSQL(\"REINDEX\")"))
    }

    @Test
    fun `a merge ends the notice only when chats came back and none failed`() {
        assertTrue(CorruptDatabaseQuarantine.mergeEndsNotice(imported = 3, failed = 0))
        assertFalse(CorruptDatabaseQuarantine.mergeEndsNotice(imported = 0, failed = 0))
        assertFalse(CorruptDatabaseQuarantine.mergeEndsNotice(imported = 2, failed = 1))
        assertFalse(CorruptDatabaseQuarantine.mergeEndsNotice(imported = 0, failed = 4))
    }

    @Test
    fun `the notice stays hidden while a salvage browser is open`() {
        val live: (String) -> Boolean = { true }
        assertFalse("not before the back stack is known", setAsideNoticeShows(null, live))
        assertTrue(setAsideNoticeShows(listOf(Screen.Backup), live))
        assertTrue(setAsideNoticeShows(listOf(Screen.Backup, Screen.BackupBrowser("archive.zip")), live))
        val salvage = Screen.BackupBrowser("temp_browse_salvage_1.zip", salvage = true, setAsideFolder = "rikka_hub-x")
        assertFalse(setAsideNoticeShows(listOf(Screen.Backup, salvage), live))
        assertTrue(salvageBrowserOpen(listOf(salvage, Screen.Backup), live))
        assertFalse(salvageBrowserOpen(listOf(Screen.BackupBrowser("archive.zip")), live))
        // After a restart the launch sweep took its zip: a dead salvage page hides nothing.
        assertFalse(salvageBrowserOpen(listOf(salvage)) { false })
        assertTrue(setAsideNoticeShows(listOf(Screen.Backup, salvage)) { false })
        // The default looks at the real file.
        val zip = tmp.newFile("temp_browse_salvage_2.zip")
        assertTrue(salvageBrowserOpen(listOf(Screen.BackupBrowser(zip.path, salvage = true))))
        assertFalse(salvageBrowserOpen(listOf(Screen.BackupBrowser(File(tmp.root, "gone.zip").path, salvage = true))))
    }

    @Test
    fun `a merge clears the notice only while it still names the merged folder`() {
        val root = File(tmp.root, "corrupt-db")
        val (first, _, _) = liveDatabase("first")
        val (second, _, _) = liveDatabase("second")
        val firstFolder = CorruptDatabaseQuarantine.quarantine(first, root, nowMs = 1_000L)!!
        val secondFolder = CorruptDatabaseQuarantine.quarantine(second, root, nowMs = 2_000L)!!

        assertFalse(CorruptDatabaseQuarantine.clearNoticeIfFor(root, firstFolder.name))
        assertFalse(CorruptDatabaseQuarantine.clearNoticeIfFor(root, ""))
        assertEquals("the newer damage's notice stays", secondFolder.name, CorruptDatabaseQuarantine.pendingNotice(root))

        assertTrue(CorruptDatabaseQuarantine.clearNoticeIfFor(root, secondFolder.name))
        assertNull(CorruptDatabaseQuarantine.pendingNotice(root))
        assertTrue("the set-aside copies stay", File(firstFolder, "rikka_hub").isFile && File(secondFolder, "rikka_hub").isFile)
    }

    @Test
    fun `a salvaged copy stays open and in place when it reports more damage`() {
        val (db, wal, _) = liveDatabase()
        val calls = mutableListOf<String>()
        val closed = mutableListOf<Boolean>()
        val callback = KeepOpenOnCorruptionCallback(RecordingCallback(calls))

        callback.onCorruption(handle(db.path, closed))
        callback.onCreate(handle(db.path, closed))

        assertTrue("the copy must stay open", closed.isEmpty())
        assertEquals("the deleting default never runs; the rest reaches Room", listOf("create"), calls)
        assertArrayEquals(byteArrayOf(1, 2, 3), db.readBytes())
        assertArrayEquals(byteArrayOf(4, 5), wal.readBytes())
        assertEquals(7, callback.version)
    }

    @Test
    fun `everything else is passed through to Room's callback`() {
        val calls = mutableListOf<String>()
        val callback = QuarantiningCallback(RecordingCallback(calls), tmp.root)

        callback.onCreate(handle("x", mutableListOf()))
        callback.onUpgrade(handle("x", mutableListOf()), 1, 7)

        assertEquals(7, callback.version)
        assertEquals(listOf("create", "upgrade"), calls)
    }

    @Test
    fun `the live database factory installs the quarantining callback`() {
        val context = RuntimeEnvironment.getApplication()
        var seen: SupportSQLiteOpenHelper.Configuration? = null
        val base = object : SupportSQLiteOpenHelper.Factory {
            override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
                seen = configuration
                return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteOpenHelper::class.java)) { _, _, _ -> null }
                    as SupportSQLiteOpenHelper
            }
        }
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(SQLiteConfiguration.DATABASE_NAME)
            .callback(RecordingCallback(mutableListOf()))
            .build()

        CorruptDatabaseQuarantine.openHelperFactory(context, base).create(configuration)

        assertEquals(SQLiteConfiguration.DATABASE_NAME, seen?.name)
        assertTrue(seen?.callback is QuarantiningCallback)
    }
}

package me.rerere.rikkahub.data.db

import me.rerere.rikkahub.testsupport.SourcePin
import java.io.File
import me.rerere.rikkahub.ui.pages.setting.storage.directorySizeBytes
import me.rerere.rikkahub.ui.pages.setting.storage.formatStorageBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M52 - storage maintenance (VACUUM pass) + the storage screen wiring. */
class StorageMaintenanceTest {


    @Test
    fun `directory size walks nested files and skips missing dirs`() {
        val root = java.nio.file.Files.createTempDirectory("size-test").toFile()
        File(root, "a").mkdirs()
        File(root, "a/b").mkdirs()
        File(root, "a/one.bin").writeBytes(ByteArray(1000))
        File(root, "a/b/two.bin").writeBytes(ByteArray(2000))
        assertEquals(3000L, directorySizeBytes(root))
        assertEquals(0L, directorySizeBytes(File(root, "missing")))
        root.deleteRecursively()
    }

    @Test
    fun `byte formatting is locale-stable`() {
        assertEquals("0 KB", formatStorageBytes(0))
        assertEquals("1.0 MB", formatStorageBytes(1024L * 1024))
        assertEquals("1.5 GB", formatStorageBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun `maintenance and screen are wired`() {
        val maintenance = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/db/DatabaseMaintenance.kt")
        assertTrue(maintenance.contains("PRAGMA freelist_count"))
        assertTrue(maintenance.contains("VACUUM"))
        assertTrue(maintenance.contains("VACUUM_MIN_FREE_BYTES"))

        val route = SourcePin.text("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(route.contains("data object SettingStorage : Screen"))
        assertTrue(route.contains("StoragePage()"))

        val strings = SourcePin.text("app/src/main/res/values/strings.xml")
        assertTrue(strings.contains("storage_clear_cache"))
        assertTrue(strings.contains("storage_clear_media"))
    }
}

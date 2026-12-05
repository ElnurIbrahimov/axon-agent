package me.rerere.rikkahub.data.sync

import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import javax.crypto.KeyGenerator

/**
 * Every restore first keeps the data it replaces as a `pre_restore_` snapshot in the auto
 * snapshot folder: listed with the auto snapshots, the newest three kept, and never pruned by
 * the auto-snapshot retention (nor the other way round).
 */
class PreRestoreSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun dir() = File(temporary.root, "auto").apply { mkdirs() }

    @Test
    fun `the archive is kept as a pre-restore snapshot and only the newest three stay`() {
        val dir = dir()
        listOf("20260101_010101", "20260102_010101", "20260103_010101", "20260104_010101").forEach {
            File(dir, "pre_restore_$it.zip").writeText(it)
        }
        File(dir, "auto_20251201_010101.zip").writeText("oldest auto")
        File(dir, "auto_20251202_010101.zip").writeText("auto")
        val archive = File(temporary.root, "backup_tmp.zip").apply { writeText("current data") }

        val kept = AutoSnapshotRunner.storePreRestoreSnapshot(archive, dir, LocalDateTime.of(2026, 2, 1, 9, 30, 0))

        assertEquals("pre_restore_20260201_093000.zip", kept.name)
        assertEquals("current data", kept.readBytes().decodeToString())
        assertFalse("the temp archive is moved, not copied", archive.exists())
        assertEquals(
            listOf(
                "auto_20251201_010101.zip",
                "auto_20251202_010101.zip",
                "pre_restore_20260103_010101.zip",
                "pre_restore_20260104_010101.zip",
                "pre_restore_20260201_093000.zip",
            ),
            dir.listFiles()!!.map { it.name }.sorted(),
        )
    }

    @Test
    fun `copies younger than a week all stay`() {
        // Trial restores used to push his real data out of the newest three.
        val dir = dir()
        listOf("20260120_010101", "20260202_010101", "20260203_010101", "20260205_010101", "20260207_010101").forEach {
            File(dir, "pre_restore_$it.zip").writeText(it)
        }
        val archive = File(temporary.root, "backup_tmp.zip").apply { writeText("current data") }

        AutoSnapshotRunner.storePreRestoreSnapshot(archive, dir, LocalDateTime.of(2026, 2, 8, 9, 30, 0))

        assertEquals(
            listOf(
                "pre_restore_20260202_010101.zip",
                "pre_restore_20260203_010101.zip",
                "pre_restore_20260205_010101.zip",
                "pre_restore_20260207_010101.zip",
                "pre_restore_20260208_093000.zip",
            ),
            dir.listFiles()!!.map { it.name }.sorted(),
        )
    }

    @Test
    fun `the sealed stores are kept beside a pre-restore copy`() {
        // The pre-restore zip holds settings with the keys masked; the sealed stores beside it
        // are what lets an undo bring his API keys, Telegram and video settings back.
        val dir = dir()
        val datastore = File(temporary.root, "datastore").apply { mkdirs() }
        val sealed = mapOf(
            "settings" to byteArrayOf(1, 2, 3, 0, -1),
            "telegram_bot" to byteArrayOf(9, 8, 7),
            "tool_approval" to byteArrayOf(42),
        )
        sealed.forEach { (name, bytes) -> File(datastore, "$name.preferences_pb").writeBytes(bytes) }
        File(datastore, "browser_prefs.preferences_pb").writeBytes(byteArrayOf(5))
        val snapshot = File(dir, "pre_restore_20260201_093000.zip").apply { writeText("zip") }

        val kept = AutoSnapshotRunner.keepSealedStores(snapshot, datastore)

        val keys = AutoSnapshotRunner.sealedStoresDir(snapshot)
        assertEquals("pre_restore_20260201_093000.keys", keys.name)
        assertEquals(3, kept)
        sealed.forEach { (name, bytes) ->
            assertTrue("$name is byte-identical", bytes.contentEquals(File(keys, "$name.preferences_pb").readBytes()))
        }
        assertEquals(
            "only the sealed stores are copied",
            listOf("settings.preferences_pb", "telegram_bot.preferences_pb", "tool_approval.preferences_pb"),
            keys.listFiles()!!.map { it.name }.sorted(),
        )
        assertEquals("the keys folder is not listed as a snapshot", listOf(snapshot.name), AutoSnapshotRunner.listSnapshots(dir).map { it.name })
    }

    @Test
    fun `a pruned pre-restore copy takes its sealed stores with it`() {
        val dir = dir()
        listOf("20260101_010101", "20260102_010101", "20260103_010101", "20260104_010101").forEach {
            File(dir, "pre_restore_$it.zip").writeText(it)
            File(dir, "pre_restore_$it.keys").mkdirs()
            File(dir, "pre_restore_$it.keys/settings.preferences_pb").writeBytes(byteArrayOf(1))
        }
        val archive = File(temporary.root, "backup_tmp.zip").apply { writeText("current data") }

        AutoSnapshotRunner.storePreRestoreSnapshot(archive, dir, LocalDateTime.of(2026, 2, 1, 9, 30, 0))

        assertFalse("the pruned copy's keys go too", File(dir, "pre_restore_20260101_010101.keys").exists())
        assertFalse(File(dir, "pre_restore_20260102_010101.keys").exists())
        assertTrue("a kept copy keeps its keys", File(dir, "pre_restore_20260103_010101.keys/settings.preferences_pb").isFile)
        assertTrue(File(dir, "pre_restore_20260104_010101.keys").isDirectory)
    }

    @Test
    fun `a sealed store that does not read back is never installed, so settings json stays`() {
        // A cut-off copy, garbage or a store sealed under a lost key would be set aside at boot
        // and the app would start on default settings, with the archive's settings.json gone.
        val key = aesKey()
        val keys = SecretKeyProvider { key }
        val otherKey = aesKey()
        val other = SecretKeyProvider { otherKey }
        val prefs = preferencesOf(stringPreferencesKey("api_key") to "sk-live")
        val plain = Buffer().also { runBlocking { PreferencesSerializer.writeTo(prefs, it) } }.readByteArray()
        val sealed = PrefsFileCipher.wrap(plain, keys)
        val opens: suspend (String, ByteArray) -> Boolean = { name, bytes -> AutoSnapshotRunner.sealedStoreOpens(name, bytes, keys) }

        fun keysDir(settings: ByteArray?): File = File(temporary.newFolder(), "pre_restore_20260201_093000.keys").apply {
            mkdirs()
            settings?.let { File(this, "settings.preferences_pb").writeBytes(it) }
            File(this, "telegram_bot.preferences_pb").writeBytes(byteArrayOf(0x13, 0x37, 0x00, 0x42))
            File(this, "video_gen.preferences_pb").writeBytes(sealed)
            File(this, "tool_approval.preferences_pb").writeBytes(plain)
        }
        fun staged(settings: ByteArray?) = runBlocking { AutoSnapshotRunner.stageableSealedStores(keysDir(settings), opens).map { it.name } }

        assertEquals(
            "a good copy is installed, garbage is not",
            listOf("settings.preferences_pb", "video_gen.preferences_pb", "tool_approval.preferences_pb"),
            staged(sealed),
        )
        val rest = listOf("video_gen.preferences_pb", "tool_approval.preferences_pb")
        assertEquals("cut off", rest, staged(sealed.copyOf(sealed.size - 5)))
        assertEquals("header only", rest, staged(sealed.copyOf(PrefsFileCipher.MAGIC.size + 3)))
        assertEquals("empty", rest, staged(ByteArray(0)))
        assertEquals("garbage", rest, staged(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9)))
        assertEquals("not sealed at all", rest, staged(plain))
        assertEquals("sealed under another key", rest, staged(PrefsFileCipher.wrap(plain, other)))
        assertEquals("missing", rest, staged(null))
        val gone = object : SecretKeyProvider {
            override fun get() = error("no new key may be made while reading")
            override fun existing(): javax.crypto.SecretKey? = null
        }
        assertFalse("no key exists any more", runBlocking { AutoSnapshotRunner.sealedStoreOpens("settings", sealed, gone) })
    }

    private fun aesKey() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `auto retention never deletes a pre-restore snapshot`() {
        val dir = dir()
        File(dir, "pre_restore_20250101_010101.zip").writeText("p")
        listOf("20260101_010101", "20260102_010101", "20260103_010101").forEach {
            File(dir, "auto_$it.zip").writeText(it)
        }

        val stale = AutoSnapshotPolicy.selectForDeletion(dir.listFiles()!!.toList(), keep = 1)

        assertEquals(listOf("auto_20260102_010101.zip", "auto_20260101_010101.zip"), stale.map { it.name })
    }

    @Test
    fun `the snapshot list shows both kinds, newest first`() {
        val dir = dir()
        File(dir, "auto_20260101_010101.zip").writeText("a")
        File(dir, "pre_restore_20260102_010101.zip").writeText("p")
        File(dir, "auto_20260103_010101.zip").writeText("b")
        File(dir, "notes.txt").writeText("x")

        val listed = AutoSnapshotRunner.listSnapshots(dir).map { it.name }

        assertEquals(
            listOf("auto_20260103_010101.zip", "pre_restore_20260102_010101.zip", "auto_20260101_010101.zip"),
            listed,
        )
        assertTrue(listed.none { it == "notes.txt" })
    }
}

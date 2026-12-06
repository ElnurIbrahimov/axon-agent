package me.rerere.rikkahub.data.sync

import android.app.Application
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.GeneralSecurityException
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

/**
 * The daily safe backup must leave the phone folder holding only an encrypted archive that
 * opens with the owner's passphrase and still carries the API keys, keep the newest N, and
 * never leave the plaintext archive behind.
 *
 * createBackup itself needs the Room database, the encrypted stores and the AndroidKeyStore,
 * so the archive here is a stand-in with the same secrets.json entry; the encrypt, write,
 * retention and passphrase steps are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SafeBackupTest {
    @get:Rule val temporary = TemporaryFolder()

    private val passphrase = "correct horse battery"
    private val apiKey = "sk-test-0123456789"

    /** The test seam: a plain directory standing in for the picked phone folder. */
    private class DirectoryFolder(val dir: File) : SafeBackupFolder {
        override fun names(): List<String> = dir.list().orEmpty().toList()
        override fun write(name: String, source: File) {
            source.copyTo(File(dir, name))
        }
        override fun delete(name: String): Boolean = File(dir, name).delete()
        override fun length(name: String): Long? = File(dir, name).takeIf { it.isFile }?.length()
    }

    private fun archiveWithKey(): File {
        val settings = Settings(providers = listOf(ProviderSetting.OpenAI(apiKey = apiKey)))
        val archive = temporary.newFile("backup_test.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("secrets.json"))
            zip.write(JsonInstant.encodeToString(settings).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
            zip.write(ByteArray(4096) { it.toByte() })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_ENTRY))
            zip.write(
                JsonInstant.encodeToString(
                    BackupManifest(conversations = listOf(BackupConversationRef("c1"), BackupConversationRef("c2"))),
                ).toByteArray(),
            )
            zip.closeEntry()
        }
        return archive
    }

    private fun folder() = DirectoryFolder(temporary.newFolder("phone-folder"))

    @Test
    fun `the written backup is encrypted, opens with the passphrase and carries the API key`() {
        val folder = folder()
        val archive = archiveWithKey()

        val result = writeSafeBackup(archive, passphrase.toCharArray(), folder, keep = 3, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0))
        val name = result.name

        assertEquals("axon_safe_20261103_030000.zip", name)
        assertEquals("the backup was opened back up and its chats counted", 2, result.chats)
        assertEquals(File(folder.dir, name).length(), result.bytes)
        assertFalse("the plaintext archive must not outlive the run", archive.exists())
        val written = File(folder.dir, name)
        assertTrue(BackupCipher.isEncrypted(written))
        assertFalse("the key must not be readable in the folder", String(written.readBytes(), Charsets.ISO_8859_1).contains(apiKey))

        val opened = File(temporary.root, "opened.zip")
        BackupCipher.decrypt(written, opened, passphrase.toCharArray())
        val secrets = ZipFile(opened).use { zip ->
            zip.getInputStream(zip.getEntry("secrets.json")).readBytes().toString(Charsets.UTF_8)
        }
        val restored = JsonInstant.decodeFromString<Settings>(secrets)
        assertEquals(apiKey, (restored.providers.single() as ProviderSetting.OpenAI).apiKey)

        assertThrows(GeneralSecurityException::class.java) {
            BackupCipher.decrypt(written, File(temporary.root, "wrong.zip"), "wrong passphrase".toCharArray())
        }
    }

    @Test
    fun `the newest safe backups and each month's newest are kept, old-named ones included, other files left alone`() {
        val folder = folder()
        listOf("20261030_030000", "20261031_030000", "20261101_030000", "20261102_030000").forEach {
            File(folder.dir, "rikkahub_safe_$it.zip").writeText("old")
        }
        File(folder.dir, "notes.txt").writeText("mine")
        File(folder.dir, "rikkahub_backup_20261001_120000.zip").writeText("a manual export")

        writeSafeBackup(archiveWithKey(), passphrase.toCharArray(), folder, keep = 3, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0))

        assertEquals(
            listOf(
                "axon_safe_20261103_030000.zip",
                "notes.txt",
                "rikkahub_backup_20261001_120000.zip",
                // October's newest stays as that month's copy.
                "rikkahub_safe_20261031_030000.zip",
                "rikkahub_safe_20261101_030000.zip",
                "rikkahub_safe_20261102_030000.zip",
            ),
            folder.names().sorted(),
        )
    }

    @Test
    fun `rotation keeps the newest few, one per recent week and one per recent month`() {
        // Daily backups from 1 June to 13 November.
        val names = generateSequence(LocalDateTime.of(2026, 6, 1, 3, 0)) { it.plusDays(1) }
            .takeWhile { !it.isAfter(LocalDateTime.of(2026, 11, 13, 3, 0)) }
            .map { safeBackupName(it) }
            .toList()
        val kept = (names - safeBackupsToDelete(names, keep = 3).toSet()).sorted()

        // The three newest are kept...
        assertTrue(kept.containsAll(listOf("axon_safe_20261111_030000.zip", "axon_safe_20261112_030000.zip", "axon_safe_20261113_030000.zip")))
        // ...plus the newest of the last four weeks (Sundays) and of the last six months.
        assertTrue(kept.contains("axon_safe_20261101_030000.zip"))
        assertTrue(kept.contains("axon_safe_20261025_030000.zip"))
        assertTrue(kept.contains("axon_safe_20261031_030000.zip"))
        assertTrue(kept.contains("axon_safe_20260630_030000.zip"))
        assertFalse("June 29 is neither newest-of-week nor of-month", kept.contains("axon_safe_20260629_030000.zip"))
        assertTrue("about a dozen copies, not 166", kept.size in 10..14)
        // A name whose date cannot be read is never deleted.
        assertTrue(safeBackupsToDelete(listOf("axon_safe_garbage.zip"), keep = 1).isEmpty())
    }

    @Test
    fun `a backup that shrank sharply is written but deletes nothing older`() {
        val folder = folder()
        listOf("20261031_030000", "20261101_030000", "20261102_030000").forEach {
            File(folder.dir, "axon_safe_$it.zip").writeText("old")
        }
        val result = writeSafeBackup(
            archiveWithKey(), passphrase.toCharArray(), folder, keep = 1,
            now = LocalDateTime.of(2026, 11, 3, 3, 0, 0),
            previous = SafeBackupBaseline(chats = 500, bytes = 0L),
        )
        assertTrue(result.keptOlder)
        assertEquals(4, folder.names().count { it.startsWith("axon_safe_") })
    }

    @Test
    fun `while shrunk, only the copies made after the last good one rotate`() {
        val folder = folder()
        // 1 Nov is the last good backup; 2-4 Nov came out small.
        listOf("20261101_030000", "20261102_030000", "20261103_030000", "20261104_030000").forEach {
            File(folder.dir, "axon_safe_$it.zip").writeText("old")
        }
        writeSafeBackup(
            archiveWithKey(), passphrase.toCharArray(), folder, keep = 2,
            now = LocalDateTime.of(2026, 11, 5, 3, 0, 0),
            previous = SafeBackupBaseline(chats = 500, bytes = 0L),
            lastGoodName = "axon_safe_20261101_030000.zip",
        )
        val left = folder.names().filter { it.startsWith("axon_safe_") }.sorted()
        assertTrue("the last good copy stays", "axon_safe_20261101_030000.zip" in left)
        assertTrue("the copy just written stays", "axon_safe_20261105_030000.zip" in left)
        assertTrue("the shrunk copies rotate instead of piling up", left.size < 5)
        // Without a known last good copy, a shrunk run deletes nothing.
        val other = DirectoryFolder(temporary.newFolder("phone-folder-2"))
        File(other.dir, "axon_safe_20261101_030000.zip").writeText("old")
        writeSafeBackup(
            archiveWithKey(), passphrase.toCharArray(), other, keep = 1,
            now = LocalDateTime.of(2026, 11, 5, 3, 0, 0),
            previous = SafeBackupBaseline(chats = 500, bytes = 0L),
        )
        assertEquals(2, other.names().count { it.startsWith("axon_safe_") })
    }

    @Test
    fun `auto snapshots keep every full-size copy for as long as they stay small`() {
        val dir = temporary.newFolder("auto")
        fun snap(name: String, bytes: Int) = File(dir, name).apply { writeBytes(ByteArray(bytes)) }
        snap("auto_20261001_030000.zip", 3_000_000)
        snap("auto_20261008_030000.zip", 3_000_000)
        // A small one after a loss: nothing full-size goes.
        val first = snap("auto_20261015_030000.zip", 100_000)
        AutoSnapshotPolicy.selectForPruning(dir.listFiles()!!.toList(), first, keep = 2).forEach { it.delete() }
        // A week later, still small: the guard still holds (it compares with the largest).
        val second = snap("auto_20261022_030000.zip", 100_000)
        AutoSnapshotPolicy.selectForPruning(dir.listFiles()!!.toList(), second, keep = 2).forEach { it.delete() }
        val third = snap("auto_20261029_030000.zip", 100_000)
        AutoSnapshotPolicy.selectForPruning(dir.listFiles()!!.toList(), third, keep = 2).forEach { it.delete() }

        val names = dir.listFiles()!!.map { it.name }.toSet()
        assertTrue("full-size copies kept", names.containsAll(listOf("auto_20261001_030000.zip", "auto_20261008_030000.zip")))
        assertEquals("the small ones rotate at keep", 2, names.count { it >= "auto_20261015" })
    }

    @Test
    fun `the shrink guard needs a real drop, not noise`() {
        val before = SafeBackupBaseline(chats = 100, bytes = 50_000_000L)
        assertFalse(safeBackupShrank(null, 0, 0))
        assertFalse(safeBackupShrank(before, 85, 40_000_000L))
        assertTrue(safeBackupShrank(before, 79, 50_000_000L))
        assertTrue(safeBackupShrank(before, 100, 20_000_000L))
        assertFalse("a tiny history can drop", safeBackupShrank(SafeBackupBaseline(5, 100_000L), 1, 10_000L))
        assertTrue(AutoSnapshotPolicy.shrankSharply(10_000_000L, 4_000_000L))
        assertFalse(AutoSnapshotPolicy.shrankSharply(null, 1L))
        assertFalse(AutoSnapshotPolicy.shrankSharply(10_000_000L, 6_000_000L))
    }

    @Test
    fun `a failed write still removes the plaintext archive and keeps the old backups`() {
        val folder = folder()
        File(folder.dir, "rikkahub_safe_20261102_030000.zip").writeText("old")
        val full = object : SafeBackupFolder by folder {
            override fun write(name: String, source: File) = throw java.io.IOException("no space left")
        }
        val archive = archiveWithKey()

        assertThrows(java.io.IOException::class.java) {
            writeSafeBackup(archive, passphrase.toCharArray(), full, keep = 1, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0))
        }

        assertFalse(archive.exists())
        assertEquals(listOf("rikkahub_safe_20261102_030000.zip"), folder.names())
    }

    @Test
    fun `a copy that arrives cut off fails the run and keeps the old backups`() {
        val folder = folder()
        File(folder.dir, "rikkahub_safe_20261102_030000.zip").writeText("old")
        val truncating = object : SafeBackupFolder by folder {
            override fun write(name: String, source: File) {
                File(folder.dir, name).writeBytes(source.readBytes().copyOf(source.length().toInt() / 2))
            }
        }

        assertThrows(java.io.IOException::class.java) {
            writeSafeBackup(archiveWithKey(), passphrase.toCharArray(), truncating, keep = 1, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0))
        }

        assertEquals("the cut-off copy is removed, the old one kept", listOf("rikkahub_safe_20261102_030000.zip"), folder.names())
    }

    @Test
    fun `kept for sending, the checked ciphertext stays and a failed write still removes it`() {
        val folder = folder()
        val archive = archiveWithKey()

        val result = writeSafeBackup(
            archive, passphrase.toCharArray(), folder, keep = 3, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0), keepEncrypted = true,
        )

        val kept = result.encrypted!!
        assertTrue(BackupCipher.isEncrypted(kept))
        assertEquals("the kept file is the copy that was checked and written", File(folder.dir, result.name).length(), kept.length())
        assertFalse("no key readable in it", String(kept.readBytes(), Charsets.ISO_8859_1).contains(apiKey))
        assertTrue(kept.delete())

        val full = object : SafeBackupFolder by folder {
            override fun write(name: String, source: File) = throw java.io.IOException("no space left")
        }
        val failing = archiveWithKey()
        assertThrows(java.io.IOException::class.java) {
            writeSafeBackup(failing, passphrase.toCharArray(), full, keep = 3, now = LocalDateTime.of(2026, 11, 4, 3, 0, 0), keepEncrypted = true)
        }
        assertFalse("a failed run never keeps a copy, plain or encrypted", failing.exists())

        val plain = writeSafeBackup(archiveWithKey(), passphrase.toCharArray(), folder, keep = 3, now = LocalDateTime.of(2026, 11, 5, 3, 0, 0))
        assertNull("not asked to keep it: nothing is kept", plain.encrypted)
    }

    @Test
    fun `an archive that does not open is never written`() {
        val folder = folder()
        val archive = temporary.newFile("broken.zip").apply { writeText("not a zip") }

        assertThrows(Exception::class.java) {
            writeSafeBackup(archive, passphrase.toCharArray(), folder, keep = 1, now = LocalDateTime.of(2026, 11, 3, 3, 0, 0))
        }
        assertTrue(folder.names().isEmpty())
    }

    @Test
    fun `the passphrase is sealed on disk and reads back`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val file = File(temporary.root, "safe_backup_pass.enc")
        val store = SafeBackupPassphraseStore(file, SecretKeyProvider { key })
        assertFalse(store.isSet())
        assertNull(store.read())

        store.write(passphrase.toCharArray())

        assertTrue(store.isSet())
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(passphrase))
        assertEquals(passphrase, String(SafeBackupPassphraseStore(file, SecretKeyProvider { key }).read()!!))
    }

    @Test
    fun `the passphrase test says whether a typed passphrase is the stored one`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = SafeBackupPassphraseStore(File(temporary.root, "pass.enc"), SecretKeyProvider { key })
        assertNull("nothing stored yet", store.matches("anything".toCharArray()))
        store.write(passphrase.toCharArray())
        assertEquals(true, store.matches(passphrase.toCharArray()))
        assertEquals(false, store.matches("$passphrase!".toCharArray()))
    }

    @Test
    fun `the monthly passphrase check is due after 30 days and only a right answer or a new passphrase resets it`() {
        val day = 24L * 60 * 60 * 1000
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val file = File(temporary.root, "checked.enc")
        var now = 100L * day
        val store = SafeBackupPassphraseStore(file, SecretKeyProvider { key }) { now }
        fun due() = safeBackupPassphraseCheckDue(enabled = true, passphraseSet = store.isSet(), lastTypedAt = store.lastTypedCorrectlyAt(), now = now)
        assertEquals("never recorded", 0L, store.lastTypedCorrectlyAt())

        store.write(passphrase.toCharArray())
        assertEquals("setting it means he just typed it", now, store.lastTypedCorrectlyAt())
        assertFalse(due())

        now += SAFE_BACKUP_PASSPHRASE_CHECK_EVERY_MS - 1
        assertFalse(due())
        now += 1
        assertTrue("30 days on, Today asks", due())

        assertEquals(false, store.matches("$passphrase?".toCharArray()))
        assertTrue("a wrong answer does not reset it", due())

        assertEquals(true, store.matches(passphrase.toCharArray()))
        assertFalse("a right answer hides it for another 30 days", due())
        assertEquals(
            "kept on disk, so a restart does not ask again",
            now,
            SafeBackupPassphraseStore(file, SecretKeyProvider { key }).lastTypedCorrectlyAt(),
        )

        now += 40 * day
        assertTrue(due())
        store.write("a new passphrase for Leonie".toCharArray())
        assertFalse("a new passphrase counts as typed", due())
    }

    @Test
    fun `the passphrase check never shows while the daily backup is off or no passphrase is set`() {
        val day = 24L * 60 * 60 * 1000
        val now = 400L * day
        assertFalse(safeBackupPassphraseCheckDue(enabled = false, passphraseSet = true, lastTypedAt = 0L, now = now))
        assertFalse(safeBackupPassphraseCheckDue(enabled = true, passphraseSet = false, lastTypedAt = 0L, now = now))
        assertTrue("one set before the check existed is asked at once", safeBackupPassphraseCheckDue(enabled = true, passphraseSet = true, lastTypedAt = 0L, now = now))
        assertTrue("a clock set back does not hide it for ever", safeBackupPassphraseCheckDue(enabled = true, passphraseSet = true, lastTypedAt = now + day, now = now))
    }

    @Test
    fun `a stored passphrase that cannot be opened is neither right nor wrong`() {
        val file = File(temporary.root, "lost-key.enc")
        val sealingKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SafeBackupPassphraseStore(file, SecretKeyProvider { sealingKey }).write(passphrase.toCharArray())
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keyGone = SafeBackupPassphraseStore(file, SecretKeyProvider { otherKey }) { Long.MAX_VALUE }
        val before = keyGone.lastTypedCorrectlyAt()

        assertNull(keyGone.matches(passphrase.toCharArray()))
        assertEquals("nothing is recorded", before, keyGone.lastTypedCorrectlyAt())
    }

    @Test
    fun `the owner is told after a failed run or three days without a backup`() {
        val now = 10L * 24 * 60 * 60 * 1000
        val fine = Settings(safeBackupEnabled = true, safeBackupLastSuccessAt = now - 60 * 60 * 1000)

        assertFalse(safeBackupNeedsAttention(fine, now))
        assertTrue(safeBackupNeedsAttention(fine.copy(safeBackupLastError = "Lost access to the backup folder."), now))
        assertTrue(safeBackupNeedsAttention(fine.copy(safeBackupLastSuccessAt = now - SAFE_BACKUP_STALE_MS), now))
        assertFalse(safeBackupNeedsAttention(fine.copy(safeBackupEnabled = false, safeBackupLastError = "x"), now))
    }

    @Test
    fun `a run the phone stopped is recorded and asks for attention`() {
        // A run the system stopped (the 10-minute worker cap, the charger pulled) used to leave
        // no trace: nothing was recorded, so the "needs attention" alert never came.
        val day = 24L * 60 * 60 * 1000
        val now = 10L * day
        val stopped = Settings(
            safeBackupEnabled = true,
            safeBackupLastSuccessAt = now - 60 * 60 * 1000,
            safeBackupLastError = SAFE_BACKUP_STOPPED,
        )
        assertTrue(safeBackupNeedsAttention(stopped, now))
        assertTrue("never told yet", safeBackupAttentionDue(lastPostedAt = 0L, now = now))
        assertFalse("at most once a day", safeBackupAttentionDue(lastPostedAt = now - day + 1, now = now))
        assertTrue(safeBackupAttentionDue(lastPostedAt = now - day, now = now))
        assertTrue("a clock set back does not silence it", safeBackupAttentionDue(lastPostedAt = now + day, now = now))

        val runner = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/sync/SafeBackup.kt")
        assertTrue(
            "the stop is written even though the run is cancelled, and a failed write cannot replace the cancellation",
            me.rerere.rikkahub.testsupport.SourcePin.contains(
                runner,
                "withContext(NonCancellable) {\n" +
                    "runCatching { settingsStore.update { it.copy(safeBackupLastError = SAFE_BACKUP_STOPPED) } }",
            ),
        )
        val worker = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/SafeBackupWorker.kt")
        val foreground = worker.indexOf("setForeground(BackgroundRunForeground.foregroundInfo(")
        assertTrue("the run goes foreground", foreground >= 0)
        assertTrue("before it starts", worker.indexOf("runner.run(") > foreground)
        val app = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        assertTrue(
            "a stale backup is noticed at launch",
            me.rerere.rikkahub.testsupport.SourcePin.contains(app, "SafeBackupWorker.noticeAtLaunch(this@AxonApp, settings, now)"),
        )
    }

    @Test
    fun `a backup switched on that never runs is noticed at launch once it has been three days`() {
        // The launch check used to skip a backup with no run at all, so one that never ran
        // (never on the charger, say) stayed silent for ever.
        val day = 24L * 60 * 60 * 1000
        val now = 30L * day
        val unstarted = Settings(safeBackupEnabled = true)

        assertEquals("first seen now", now, safeBackupUnstartedSince(unstarted, stored = 0L, now = now))
        val since = now - day
        assertEquals("kept from the first sighting", since, safeBackupUnstartedSince(unstarted, stored = since, now = now))
        assertFalse("not the day he turns it on", safeBackupLaunchWarns(unstarted, unstartedSince = now, now = now))
        assertFalse(safeBackupLaunchWarns(unstarted, unstartedSince = now - SAFE_BACKUP_STALE_MS + 1, now = now))
        assertTrue("three days on, it warns", safeBackupLaunchWarns(unstarted, unstartedSince = now - SAFE_BACKUP_STALE_MS, now = now))

        val ran = unstarted.copy(safeBackupLastSuccessAt = now - SAFE_BACKUP_STALE_MS)
        assertEquals("a backup that has run is not 'unstarted'", 0L, safeBackupUnstartedSince(ran, stored = since, now = now))
        assertTrue(safeBackupLaunchWarns(ran, unstartedSince = 0L, now = now))
        val failed = unstarted.copy(safeBackupLastError = SAFE_BACKUP_STOPPED)
        assertEquals(0L, safeBackupUnstartedSince(failed, stored = since, now = now))
        assertTrue(safeBackupLaunchWarns(failed, unstartedSince = 0L, now = now))
        val off = unstarted.copy(safeBackupEnabled = false)
        assertEquals("switched off forgets the sighting", 0L, safeBackupUnstartedSince(off, stored = since, now = now))
        assertFalse(safeBackupLaunchWarns(off, unstartedSince = 0L, now = now))
    }

    @Test
    fun `running out of memory is recorded, not lost`() {
        // An OutOfMemoryError is not an Exception: it escaped every catch, nothing was recorded,
        // the worker crashed, and the "needs attention" notification never came.
        val message = safeBackupFailureMessage(OutOfMemoryError("Failed to allocate 268435456 bytes"))
        assertTrue(message, message != null && message.contains("memory"))
    }

    @Test
    fun `cancellation still propagates and ordinary failures keep their messages`() {
        assertNull(safeBackupFailureMessage(kotlinx.coroutines.CancellationException("stopped")))
        assertEquals("Could not write the backup: disk full", safeBackupFailureMessage(java.io.IOException("disk full")))
        assertEquals("Backup failed: boom", safeBackupFailureMessage(IllegalStateException("boom")))
    }

    @Test
    fun `a daily run the system restarts the same night does not write and rotate again`() {
        val hour = 60L * 60 * 1000
        val now = 100L * 24 * hour
        val recently = { last: Long, at: Long -> me.rerere.rikkahub.service.safeBackupRanRecently(last, at) }
        assertTrue("written an hour ago", recently(now - hour, now))
        assertFalse("yesterday's run", recently(now - 24 * hour, now))
        assertFalse("never ran", recently(0L, now))
        assertFalse("a clock set back does not stop it for ever", recently(now + hour, now))
    }
}

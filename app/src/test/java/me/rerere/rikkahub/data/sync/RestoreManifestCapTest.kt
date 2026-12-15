package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Restore read the manifest with a 256 KiB cap while the browser read it with 32 MiB. The
 * manifest lists every chat, so past roughly 1,500 chats restore dropped it: the archive's say
 * over what to extract was lost, and the old settings migrations ran again on current settings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreManifestCapTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `a big history's manifest is read whole`() {
        val chats = (1..20_000).map { i ->
            BackupConversationRef(id = "chat-$i", title = "Trip planning, day $i", assistantId = "assistant-1", updateAt = i.toLong(), messageCount = 40)
        }
        val manifest = BackupManifest(includesDatabase = true, includesFiles = true, conversationCount = chats.size, conversations = chats)
        val text = JsonInstant.encodeToString(BackupManifest.serializer(), manifest)
        assertTrue("the fixture is past the old 256 KiB cap: ${text.length}", text.length > 256 * 1024)

        val (present, read) = ZipFile(archive(text)).use { readArchiveManifest(it, JsonInstant) }

        assertTrue(present)
        assertEquals(true, read?.includesDatabase)
        assertEquals(true, read?.includesFiles)
        assertEquals(20_000, read?.conversations?.size)
    }

    @Test
    fun `an archive with a manifest it cannot read still counts as current-format settings`() {
        val (present, read) = ZipFile(archive("{ not a manifest")).use { readArchiveManifest(it, JsonInstant) }
        assertTrue(present)
        assertNull(read)

        val settings = """{"contextCompactionTargetTokensK":2}"""
        val target = JsonInstant.parseToJsonElement(restorableSettingsJson(settings, present)).jsonObject["contextCompactionTargetTokensK"]
        assertEquals("a deliberate 2K target stays", "2", target.toString())
    }

    @Test
    fun `an archive without a manifest is an old one`() {
        val (present, read) = ZipFile(archive(manifest = null)).use { readArchiveManifest(it, JsonInstant) }
        assertEquals(false, present)
        assertNull(read)
        val settings = """{"contextCompactionTargetTokensK":2}"""
        assertEquals(JsonNull, JsonInstant.parseToJsonElement(restorableSettingsJson(settings, present)).jsonObject["contextCompactionTargetTokensK"])
    }

    private fun archive(manifest: String?): File {
        val file = temp.newFile()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("settings.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
            if (manifest != null) {
                zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_ENTRY))
                zip.write(manifest.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }
}

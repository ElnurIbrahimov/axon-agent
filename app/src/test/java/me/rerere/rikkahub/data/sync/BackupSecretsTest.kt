package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.pages.backup.defaultLocalExportItems
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 5.1 pins: the DEFAULT backup payload never carries credentials — they are masked in
 * settings.json and only present in secrets.json when the caller explicitly asked for them
 * (the local-export checklist defaults to everything BUT Credentials; remote syncs carry
 * only DATABASE+FILES by default).
 */
class BackupSecretsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `credential-shaped settings fields are masked in the default payload`() {
        val raw = """
            {"providers":[{"apiKey":"sk-live-123","name":"openai"}],
             "webDavConfig":{"password":"dav-pass","url":"https://dav.example"},
             "telegramBotToken":"111:AAA"}
        """.trimIndent()
        val redacted = redactSettingsJsonForBackup(json, raw)
        assertFalse("provider apiKey leaked", redacted.contains("sk-live-123"))
        assertFalse("webdav password leaked", redacted.contains("dav-pass"))
        assertFalse("bot token leaked", redacted.contains("111:AAA"))
        assertTrue("non-secret fields must survive", redacted.contains("openai"))
        assertTrue("non-secret fields must survive", redacted.contains("https://dav.example"))
    }

    @Test
    fun `mcp header pairs with vendor auth names are masked in the default payload`() {
        // Security round: the segment matcher (shared with McpHeaderRedactor) must catch
        // X-Auth / X-Key / X-Hub-Signature - previously these escaped because the shared
        // matcher only knew substring names while the header redactor knew segments.
        val raw = """{"mcpServers":[{"headers":[["X-Auth","tok-123"],["X-Key","k-456"],["X-Hub-Signature","sig-789"],["Content-Type","application/json"]]}]}"""
        val redacted = redactSettingsJsonForBackup(json, raw)
        assertFalse("X-Auth value leaked", redacted.contains("tok-123"))
        assertFalse("X-Key value leaked", redacted.contains("k-456"))
        assertFalse("X-Hub-Signature value leaked", redacted.contains("sig-789"))
        assertTrue("plain header must survive", redacted.contains("application/json"))
    }

    @Test
    fun `redacted payload stays decodable and keeps unrelated fields`() {
        val raw = """{"providers":[],"assistantId":"abc","webServerPort":8080}"""
        val redacted = redactSettingsJsonForBackup(json, raw)
        assertTrue(redacted.contains("assistantId"))
        assertTrue(redacted.contains("8080"))
        // The redactor only touches credential-shaped keys: nothing was deleted outright.
        assertTrue(json.parseToJsonElement(redacted).toString().contains("assistantId"))
    }

    @Test
    fun `local export checklist defaults exclude credentials`() {
        // Security round: the local export UI starts from this list; it used to default to
        // ALL entries (credentials on), contradicting the documented Off-by-default intent.
        val items = defaultLocalExportItems()
        assertFalse(
            "the local export default must not include CREDENTIALS",
            WebDavConfig.BackupItem.CREDENTIALS in items,
        )
        assertTrue(WebDavConfig.BackupItem.DATABASE in items)
        assertTrue(WebDavConfig.BackupItem.FILES in items)
        assertTrue(WebDavConfig.BackupItem.WORKSPACE in items)
    }

    @Test
    fun `credentials are not part of either backup item default`() {
        assertFalse(
            "local/remote backup items must not default to CREDENTIALS",
            WebDavConfig.BackupItem.CREDENTIALS in WebDavConfig().items,
        )
        assertFalse(
            "S3 backup items must not default to CREDENTIALS",
            S3Config.BackupItem.CREDENTIALS in S3Config().items,
        )
    }
}

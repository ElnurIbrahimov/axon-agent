package me.rerere.rikkahub.data.sync

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 06-F1 - restoring a DEFAULT (credentials-less) backup used to overwrite the
 * live API keys / passwords with the literal redaction mask "***". [mergeLiveCredentials]
 * takes the live value for every masked leaf (blanking it when no live counterpart
 * exists - the mask must never round-trip), while everything non-masked still restores
 * from the backup. These tests pin the merge semantics and the stageRestore wiring.
 */
class BackupCredentialMergeTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private val roundTripLive = """
        {"assistants":[{"id":"a1",
          "customHeaders":[{"name":"X-Api-Key","value":"sk-live-header"},{"name":"Accept","value":"application/json"}],
          "customBodies":[{"key":"max_tokens","value":4096},{"key":"temperature","value":0.2}],
          "modeInjections":[{"id":"m1","name":"Secret persona","content":"Answer tersely."}]}]}
    """.trimIndent()

    @Test
    fun `a credential-free export restores to exactly the live settings`() {
        // The default export masks secrets; restoring it must give back the live settings, not
        // "***" in a header value, a masked max_tokens, or a masked injection body.
        val live = json.parseToJsonElement(roundTripLive)
        val exported = me.rerere.rikkahub.utils.SecretRedaction.redact(live)

        assertFalse("the header credential must not be in the archive", exported.toString().contains("sk-live-header"))
        assertEquals(live, mergeLiveCredentials(exported, live))
    }

    @Test
    fun `an import with no live counterpart never keeps the mask`() {
        // Importing an assistant that does not exist on this device: there is no live value to
        // take, so a masked credential must become blank rather than the literal mask.
        val exported = me.rerere.rikkahub.utils.SecretRedaction.redact(json.parseToJsonElement(roundTripLive))
        val imported = mergeLiveCredentials(exported, null)
        assertFalse(imported.toString().contains(me.rerere.rikkahub.utils.SecretRedaction.MASK))
    }

    @Test
    fun `masked provider keys take the live value, other fields stay from the backup`() {
        val backup = json.parseToJsonElement(
            """{"providers":[{"id":"p1","apiKey":"***","name":"openai"}],"webServerPort":8080}"""
        )
        val live = json.parseToJsonElement(
            """{"providers":[{"id":"p1","apiKey":"sk-live-123","name":"openai"}],"webServerPort":1}"""
        )
        val merged = mergeLiveCredentials(backup, live)
        val provider = merged.jsonObject["providers"]!!.jsonArray[0].jsonObject
        assertEquals("sk-live-123", provider["apiKey"]!!.jsonPrimitive.content)
        assertEquals("openai", provider["name"]!!.jsonPrimitive.content)
        assertEquals(
            "non-secret fields come from the backup, not live",
            8080,
            merged.jsonObject["webServerPort"]!!.jsonPrimitive.int,
        )
    }

    @Test
    fun `provider list survives reordering - entries matched by id`() {
        val backup = json.parseToJsonElement(
            """{"providers":[{"id":"p1","apiKey":"***"},{"id":"p2","apiKey":"***"}]}"""
        )
        val live = json.parseToJsonElement(
            """{"providers":[{"id":"p2","apiKey":"key-two"},{"id":"p1","apiKey":"key-one"}]}"""
        )
        val merged = mergeLiveCredentials(backup, live).jsonObject["providers"]!!.jsonArray
        assertEquals("key-one", merged[0].jsonObject["apiKey"]!!.jsonPrimitive.content)
        assertEquals("key-two", merged[1].jsonObject["apiKey"]!!.jsonPrimitive.content)
    }

    @Test
    fun `masked value with no live counterpart becomes empty, never the literal mask`() {
        val backup = json.parseToJsonElement(
            """{"telegramBotToken":"***","webDavConfig":{"password":"***","url":"https://dav.example"}}"""
        )
        val merged = mergeLiveCredentials(backup, null)
        val text = json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), merged)
        assertFalse("the literal mask must not survive into settings", text.contains("\"***\""))
        assertEquals("", merged.jsonObject["telegramBotToken"]!!.jsonPrimitive.content)
        assertEquals("", merged.jsonObject["webDavConfig"]!!.jsonObject["password"]!!.jsonPrimitive.content)
        assertEquals("https://dav.example", merged.jsonObject["webDavConfig"]!!.jsonObject["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a live value that is itself the mask is treated as missing`() {
        val backup = json.parseToJsonElement("""{"webDavConfig":{"password":"***"}}""")
        val live = json.parseToJsonElement("""{"webDavConfig":{"password":"***"}}""")
        val merged = mergeLiveCredentials(backup, live)
        assertEquals("", merged.jsonObject["webDavConfig"]!!.jsonObject["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mcp header pairs are matched by name, not position`() {
        val backup = json.parseToJsonElement(
            """{"mcpServers":[{"headers":[["X-Api-Key","***"],["Content-Type","application/json"]]}]}"""
        )
        val live = json.parseToJsonElement(
            """{"mcpServers":[{"headers":[["Content-Type","application/json"],["X-Api-Key","live-key"]]}]}"""
        )
        val merged = mergeLiveCredentials(backup, live)
        val headers = merged.jsonObject["mcpServers"]!!.jsonArray[0].jsonObject["headers"]!!.jsonArray
        assertEquals("live-key", headers[0].jsonArray[1].jsonPrimitive.content)
        assertEquals("application/json", headers[1].jsonArray[1].jsonPrimitive.content)
    }

    @Test
    fun `non-masked backup values always win over live`() {
        val backup = json.parseToJsonElement("""{"providers":[{"id":"p1","apiKey":"sk-from-secrets-json"}]}""")
        val live = json.parseToJsonElement("""{"providers":[{"id":"p1","apiKey":"sk-live"}]}""")
        val merged = mergeLiveCredentials(backup, live)
        assertEquals(
            "sk-from-secrets-json",
            merged.jsonObject["providers"]!!.jsonArray[0].jsonObject["apiKey"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `stageRestore wires the merge only for the masked path and reads live settings`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "merged through the helper",
            src.contains("mergeLiveCredentials(backupElement, liveElement)"),
        )
        assertTrue(
            "the merge reads the live settings store",
            src.contains("settingsStore.settingsFlowRaw.first()") &&
                src.contains("json.parseToJsonElement(json.encodeToString(it))"),
        )
        assertTrue(
            "secrets.json still skips the merge",
            src.contains("val decoded = if (settingsSource === secretsFile)"),
        )
    }

    @Test
    fun `a provider added after the backup survives the restore`() {
        // Monday's DeepSeek key, then Wednesday's restore of Sunday's backup: the archive has
        // never heard of that provider, so the restore must not drop it.
        val old = me.rerere.ai.provider.ProviderSetting.OpenAI(name = "openai", apiKey = "sk-archive")
        val restored = me.rerere.rikkahub.data.datastore.Settings(providers = listOf(old))
        val added = me.rerere.ai.provider.ProviderSetting.OpenAI(name = "deepseek", apiKey = "sk-monday")
        val live = me.rerere.rikkahub.data.datastore.Settings(
            providers = listOf(old.copy(apiKey = "sk-live"), added),
        )

        val merged = keepLiveOnlyProviders(restored, live)

        assertEquals(listOf(old, added), merged.providers)
        assertEquals(
            "the archive's copy of a shared provider wins",
            "sk-archive",
            (merged.providers[0] as me.rerere.ai.provider.ProviderSetting.OpenAI).apiKey,
        )
    }

    @Test
    fun `an unreadable live store adds nothing`() {
        val restored = me.rerere.rikkahub.data.datastore.Settings(
            providers = listOf(me.rerere.ai.provider.ProviderSetting.OpenAI(name = "openai")),
        )
        val placeholder = me.rerere.rikkahub.data.datastore.Settings(
            init = true,
            providers = listOf(me.rerere.ai.provider.ProviderSetting.OpenAI(name = "stray")),
        )

        assertEquals(restored, keepLiveOnlyProviders(restored, null))
        assertEquals(restored, keepLiveOnlyProviders(restored, placeholder))
    }

    @Test
    fun `stageRestore keeps live-only providers on both branches before writing`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        val keep = src.indexOf("keepLiveOnlyProviders(decoded, live)")
        val write = src.indexOf("PendingRestore.writeDurably(settingsFile")
        assertTrue("the providers are merged", keep >= 0)
        assertTrue("before the staged settings are written", write > keep)
    }

    @Test
    fun `an undo restore installs only sealed stores that read back and keeps settings json otherwise`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the pre-restore copy keeps the sealed stores beside it",
            src.contains("AutoSnapshotRunner.keepSealedStores(kept, File(context.filesDir, \"datastore\"))"),
        )
        val stage = src.indexOf("suspend fun stageRestore(")
        val checked = src.indexOf("AutoSnapshotRunner.stageableSealedStores(sealedStores)", stage)
        val opens = src.indexOf("AutoSnapshotRunner.sealedStoreOpens(name, bytes)", checked)
        val staged = src.indexOf("for (sealed in staged)", opens)
        val guard = src.indexOf("if (staged.any { it.name == \"settings.preferences_pb\" }) {", staged)
        val dropped = src.indexOf("settingsFile.delete()", stage)
        val publish = src.indexOf("restore.publish(staging)", stage)
        assertTrue("stageRestore checks each sealed store reads back", checked > stage && opens > checked)
        assertTrue("stages only those", staged > opens)
        assertTrue("deletes settings.json only when the settings store was staged", guard > staged && dropped > guard)
        assertTrue("before the restore is published", publish > dropped)
    }

    @Test
    fun `dialog note string exists in en and zh`() {
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        assertTrue(en.contains("backup_page_import_masked_credentials_note"))
        assertTrue(zh.contains("backup_page_import_masked_credentials_note"))
    }
}

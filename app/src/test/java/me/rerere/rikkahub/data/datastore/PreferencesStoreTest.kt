package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class PreferencesStoreTest {
    @Test
    fun `compression target defaults to one percent of the active context`() {
        val settings = Settings()

        assertEquals(3_720, settings.getContextCompactionTargetTokens(372_000))
    }

    @Test
    fun `compression target uses a safe fallback without model metadata`() {
        val settings = Settings(contextCompactionTargetTokensK = null)

        assertEquals(2_000, settings.getContextCompactionTargetTokens(null))
        assertEquals(2_000, settings.getContextCompactionTargetTokens(0))
    }

    @Test
    fun `token threshold supplies context metadata for the one percent default`() {
        val settings = Settings(
            contextCompactionTargetTokensK = null,
            autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
            autoCompactionThresholdTokensK = 372,
        )

        assertEquals(372_000, settings.getCompactionContextLength(null))
        assertEquals(3_720, settings.getContextCompactionTargetTokens(
            settings.getCompactionContextLength(null),
        ))
    }

    @Test
    fun `explicit compression target overrides the fixed default`() {
        val settings = Settings(contextCompactionTargetTokensK = 30)

        assertEquals(30_000, settings.getContextCompactionTargetTokens(372_000))
    }

    /**
     * #36: `subAgents` is a new field on [Settings]. An install that predates it wrote
     * JSON with no "subAgents" key at all - reproduced here by stripping the key from a fresh
     * encode - and it MUST still decode, defaulting to an empty list, the same way the
     * `mcpServers` / `assistants` list fields already do.
     */
    @Test
    fun `settings decodes when the subAgents key is absent, as in a pre-existing install`() {
        val fullJson = JsonInstant.encodeToString(Settings())
        val withoutSubAgents = JsonObject(
            JsonInstant.parseToJsonElement(fullJson).jsonObject.filterKeys { it != "subAgents" }
        )

        val decoded = JsonInstant.decodeFromString<Settings>(withoutSubAgents.toString())

        assertTrue(decoded.subAgents.isEmpty())
    }

    /**
     * Upstream RikkaHub added `MAX` (@SerialName "max") to `ReasoningLevel` on 2026-08-14. An
     * assistant JSON exported by upstream (or by this app after the level was added) carries
     * that literal string, so it MUST decode back to [ReasoningLevel.MAX] instead of failing
     * with an unknown-enum-constant error.
     */
    @Test
    fun `assistant decodes a reasoningLevel of max, as exported by upstream RikkaHub`() {
        val fullJson = JsonInstant.encodeToString(Assistant())
        val withMaxReasoning = JsonObject(
            JsonInstant.parseToJsonElement(fullJson).jsonObject.toMutableMap().apply {
                put("reasoningLevel", JsonPrimitive("max"))
            }
        )

        val decoded = JsonInstant.decodeFromString<Assistant>(withMaxReasoning.toString())

        assertEquals(ReasoningLevel.MAX, decoded.reasoningLevel)
    }

    /**
     * The loopback-only default is enforced at the READ path, not by the data-class default:
     * `preferences[...] == true` resolved a missing key to false and shadowed the declared
     * `true`, so enabling the web server bound 0.0.0.0 on every install that never touched
     * the toggle. A missing key must resolve to true; an explicit user choice is preserved.
     */
    @Test
    fun `web server localhost-only resolves to true when the preference has never been set`() {
        assertEquals(true, resolveWebServerLocalhostOnly(null))
        assertEquals(true, resolveWebServerLocalhostOnly(true))
        assertEquals(false, resolveWebServerLocalhostOnly(false))
    }

    /**
     * Completion notifications default ON at the READ path (`!= false`): a missing key must
     * resolve to true so installs that never touched the toggle still get the delivery path
     * for scheduled results. Mirrors the localhost-only resolver above.
     */
    @Test
    fun `cron notify setting is wired through the key-value mapping and defaults on`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("booleanPreferencesKey(\"cron_notify_on_success\")"))
        assertTrue(src.contains("preferences[CRON_NOTIFY_ON_SUCCESS] = settings.cronNotifyOnSuccess"))
        assertTrue(src.contains("cronNotifyOnSuccess = preferences[CRON_NOTIFY_ON_SUCCESS] != false"))
    }

    @Test
    fun `cron notify defaults true when the key is absent from an old install`() {
        val fullJson = JsonInstant.encodeToString(Settings())
        val withoutKey = JsonObject(
            JsonInstant.parseToJsonElement(fullJson).jsonObject.filterKeys { it != "cronNotifyOnSuccess" }
        )

        val decoded = JsonInstant.decodeFromString<Settings>(withoutKey.toString())

        assertTrue(decoded.cronNotifyOnSuccess)
    }

    /**
     * A settings document from before the weekly-copy marker and the off-phone record (an older
     * backup, an older install) decodes with the marker unset, so the weekly copy is switched on
     * once, and with no off-phone history, so Today waits for the first try before it says anything.
     */
    @Test
    fun `an older settings document decodes with no weekly-copy marker and no off-phone history`() {
        val newer = Settings(
            autoSnapshotDefaultApplied = true,
            safeBackupOffPhoneAt = 1_700_000_000_000L,
            safeBackupOffPhoneNote = "Sent to WebDAV.",
            safeBackupOffPhoneSince = 1_690_000_000_000L,
        )
        val older = JsonObject(
            JsonInstant.parseToJsonElement(JsonInstant.encodeToString(newer)).jsonObject.filterKeys {
                it !in setOf("autoSnapshotDefaultApplied", "safeBackupOffPhoneAt", "safeBackupOffPhoneNote", "safeBackupOffPhoneSince")
            },
        )

        val decoded = JsonInstant.decodeFromString<Settings>(older.toString())

        assertFalse(decoded.autoSnapshotDefaultApplied)
        assertEquals(0L, decoded.safeBackupOffPhoneAt)
        assertEquals("", decoded.safeBackupOffPhoneNote)
        assertEquals(0L, decoded.safeBackupOffPhoneSince)
        // And a newer one carries them through a restore.
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(newer))
        assertTrue(restored.autoSnapshotDefaultApplied)
        assertEquals(newer.safeBackupOffPhoneAt, restored.safeBackupOffPhoneAt)
        assertEquals(newer.safeBackupOffPhoneNote, restored.safeBackupOffPhoneNote)
    }

    @Test
    fun `cron notify off round-trips through settings serialization`() {
        val decoded = JsonInstant.decodeFromString<Settings>(
            JsonInstant.encodeToString(Settings(cronNotifyOnSuccess = false))
        )

        assertFalse(decoded.cronNotifyOnSuccess)
    }

    /**
     * The upstream "rikkahub" search kind is gone. A backup whose settings still list one must
     * restore whole: that entry dropped, the other search entries kept in order, nothing else lost.
     */
    @Test
    fun `settings holding a removed rikkahub search entry decode without it and keep the rest`() {
        val bing = SearchServiceOptions.BingLocalOptions(id = Uuid.parse("00000000-0000-4000-8000-00000000000a"))
        val tavily = SearchServiceOptions.TavilyOptions(
            id = Uuid.parse("00000000-0000-4000-8000-00000000000b"),
            apiKey = "sam-key",
        )
        val document = JsonInstant.parseToJsonElement(
            JsonInstant.encodeToString(Settings(searchServices = listOf(bing, tavily), cronNotifyOnSuccess = false))
        ).jsonObject
        val stored = document.getValue("searchServices").jsonArray
        val removedKind = JsonObject(
            mapOf(
                "type" to JsonPrimitive("rikkahub"),
                "id" to JsonPrimitive("00000000-0000-4000-8000-00000000000c"),
                "apiKey" to JsonPrimitive("dana-key"),
                "depth" to JsonPrimitive("deep"),
            )
        )
        val backup = JsonObject(document + ("searchServices" to JsonArray(listOf(stored[0], removedKind, stored[1]))))

        val decoded = JsonInstant.decodeFromString<Settings>(backup.toString())

        assertEquals(listOf(bing, tavily), decoded.searchServices)
        assertFalse(decoded.cronNotifyOnSuccess)
    }

    @Test
    fun `known search entries encode as a plain list and read back unchanged`() {
        val services = listOf(
            SearchServiceOptions.DuckDuckGoOptions(id = Uuid.parse("00000000-0000-4000-8000-00000000000d"), region = "az-en"),
            SearchServiceOptions.SearXNGOptions(
                id = Uuid.parse("00000000-0000-4000-8000-00000000000e"),
                url = "https://search.leonie.example",
                username = "leonie",
            ),
        )
        val settings = Settings(searchServices = services)

        val encoded = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(settings)).jsonObject
            .getValue("searchServices")
        val plain = JsonInstant.parseToJsonElement(
            JsonInstant.encodeToString(ListSerializer(SearchServiceOptions.serializer()), services)
        )

        assertEquals(plain, encoded)
        assertEquals(services, JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings)).searchServices)
    }

    /**
     * The assist toggles and model-metadata auto-refresh are data-class fields with live
     * consumers but had NO DataStore mapping: they silently reverted on restart and no
     * backup could carry them. Pin all four through the key-value mapping.
     */
    @Test
    fun `assist and model-metadata toggles round-trip through the key-value mapping`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        listOf(
            "booleanPreferencesKey(\"assist_include_screen_text\")",
            "booleanPreferencesKey(\"assist_include_screenshot\")",
            "booleanPreferencesKey(\"assist_voice_reply\")",
            "booleanPreferencesKey(\"model_metadata_auto_refresh\")",
            "preferences[ASSIST_INCLUDE_SCREEN_TEXT] = settings.assistIncludeScreenText",
            "preferences[ASSIST_INCLUDE_SCREENSHOT] = settings.assistIncludeScreenshot",
            "preferences[ASSIST_VOICE_REPLY] = settings.assistVoiceReply",
            "preferences[MODEL_METADATA_AUTO_REFRESH] = settings.modelMetadataAutoRefresh",
            "assistIncludeScreenText = preferences[ASSIST_INCLUDE_SCREEN_TEXT] != false",
            "assistIncludeScreenshot = preferences[ASSIST_INCLUDE_SCREENSHOT] != false",
            "assistVoiceReply = preferences[ASSIST_VOICE_REPLY] == true",
            "modelMetadataAutoRefresh = preferences[MODEL_METADATA_AUTO_REFRESH] != false",
        ).forEach { marker -> assertTrue("missing: $marker", src.contains(marker)) }
    }

    private fun repoFile(relative: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (java.io.File(dir, "settings.gradle.kts").exists()) return java.io.File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }
}

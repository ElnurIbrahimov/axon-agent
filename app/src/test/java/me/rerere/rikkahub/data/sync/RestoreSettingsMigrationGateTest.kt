package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Restore ran every legacy settings migration on every archive. The last one turns a stored
 * compaction target of 2 (the old default's encoding) into "automatic", so restoring a current
 * backup silently undid a deliberate 2K setting. Archives with a manifest (2026-09-29 onwards) were
 * written after the last settings-format change and are read as they are.
 */
class RestoreSettingsMigrationGateTest {

    private val settings = """{"contextCompactionTargetTokensK":2}"""

    private fun target(json: String) = JsonInstant.parseToJsonElement(json).jsonObject["contextCompactionTargetTokensK"]

    @Test
    fun `a current archive keeps its settings as written`() {
        assertEquals("2", target(restorableSettingsJson(settings, archiveHasManifest = true)).toString())
    }

    @Test
    fun `an archive from before manifests is still migrated`() {
        assertEquals(JsonNull, target(restorableSettingsJson(settings, archiveHasManifest = false)))
    }
}

package me.rerere.rikkahub.data.ai.transformers

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - cache-friendly placeholders: volatile values ride the per-turn block
 * instead of being substituted in place (so the stable prefix stays cacheable), the
 * decision helper is pure, and the toggle/plumbing are wired end to end.
 */
class PlaceholderCacheTest {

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

    private val info = PlaceholderInfo(displayName = {}, resolver = { "v" })

    @Test
    fun `defer decision matrix`() {
        val sink = mutableMapOf<String, String>()
        assertTrue(shouldDeferVolatilePlaceholder(info.copy(volatile = true), cacheFriendly = true, sink = sink))
        assertFalse("toggle off -> legacy substitution", shouldDeferVolatilePlaceholder(info.copy(volatile = true), cacheFriendly = false, sink = sink))
        assertFalse("stable value -> always substituted", shouldDeferVolatilePlaceholder(info.copy(volatile = false), cacheFriendly = true, sink = sink))
        assertFalse("no sink -> cannot defer", shouldDeferVolatilePlaceholder(info.copy(volatile = true), cacheFriendly = true, sink = null))
    }

    @Test
    fun `only date and battery are marked volatile`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/transformers/PlaceholderTransformer.kt").readText().replace("\r\n", "\n")
        assertTrue("cur_date volatile", src.contains("placeholder(\"cur_date\", { Text(stringResource(R.string.placeholder_current_date)) }, volatile = true)"))
        assertTrue("battery_level volatile", src.contains("placeholder(\"battery_level\", { Text(stringResource(R.string.placeholder_battery_level)) }, volatile = true)"))
        assertTrue("exactly two volatile marks", Regex("volatile = true").findAll(src).count() == 2)
    }

    @Test
    fun `transformer records deferred values into the sink`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/transformers/PlaceholderTransformer.kt").readText().replace("\r\n", "\n")
        assertTrue("reads the toggle", src.contains("ctx.settings.displaySetting.cacheFriendlyPlaceholders"))
        assertTrue("reads the sink", src.contains("val sink = ctx.volatilePlaceholderValues"))
        assertTrue("records instead of substituting", src.contains("sink[key] = value"))
        assertTrue("skips substitution", src.contains("return@forEach"))
    }

    @Test
    fun `loop assembles the volatile block after transforms and carries the sink`() {
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue("sink created", loop.contains("val volatilePlaceholderValues = HashMap<String, String>()"))
        assertTrue("sink passed into transforms", loop.contains("volatilePlaceholderValues = volatilePlaceholderValues,"))
        assertTrue("sink lines appended", loop.contains("volatilePlaceholderValues.forEach { (key, value) ->"))
        val transformsIdx = loop.indexOf("volatilePlaceholderValues = volatilePlaceholderValues,")
        val blockIdx = loop.indexOf("val volatileBlock = buildString {")
        assertTrue("block built AFTER transforms", blockIdx > transformsIdx)
    }

    @Test
    fun `toggle defaults on and is exposed in display settings`() {
        val prefs = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue("default on", prefs.contains("val cacheFriendlyPlaceholders: Boolean = true"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingPreferencesGeneralPage.kt").readText().replace("\r\n", "\n")
        assertTrue("toggle row", page.contains("displaySetting.copy(cacheFriendlyPlaceholders = it)"))
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        assertTrue(en.contains("setting_display_page_cache_friendly_placeholders_title"))
        assertTrue(zh.contains("setting_display_page_cache_friendly_placeholders_title"))
    }

    @Test
    fun `a placeholder is resolved only when the text uses it`() {
        assertTrue(usesPlaceholder("Battery: {battery_level}%", "battery_level"))
        assertTrue(usesPlaceholder("Hi {{USER}}", "user"))
        assertFalse(usesPlaceholder("plain text with {braces}", "battery_level"))
    }
}

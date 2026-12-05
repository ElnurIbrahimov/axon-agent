package me.rerere.rikkahub

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * i18n round - the maintained locales are `values` (en) and `values-zh`; this test keeps
 * them key-for-key so a string added to one without the other fails here. It replaces the
 * signal of lint's MissingTranslation check, which is disabled because the other six
 * locales (ja/ko/ru/ar/zh-rTW) are upstream-carried and intentionally partial.
 */
class StringParityTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun namesIn(path: String): Set<String> {
        val text = repoFile(path).readText().replace("\r\n", "\n")
        val tags = listOf("string", "plurals", "string-array")
        return tags.flatMap { tag ->
            Regex("<" + tag + "\\s+name=\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }
        }.toSet()
    }

    @Test
    fun `en and zh strings stay key-for-key`() {
        val en = namesIn("app/src/main/res/values/strings.xml")
        val zh = namesIn("app/src/main/res/values-zh/strings.xml")

        val missingInZh = (en - zh).sorted()
        val extraInZh = (zh - en).sorted()
        assertEquals("strings missing from values-zh: $missingInZh", emptyList<String>(), missingInZh)
        assertEquals("strings in values-zh but not values: $extraInZh", emptyList<String>(), extraInZh)
        // deep-10 D10-M10 - the floor was 2500 while the real set is 3409; a floor that far below
        // reality cannot notice a deleted block of strings.
        assertTrue("expected a substantial string set, got ${en.size}", en.size > 3300)
    }
}

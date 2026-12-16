package me.rerere.rikkahub

import android.app.Application
import android.content.res.Configuration
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The app is Axon Agent. No string in any locale (the app's and the OAuth pages') and no
 * bundled skill may say "Rikka"; the one exception is the licence credit, which AGPL-3.0
 * requires. Read through Android's own resources and assets, as the app reads them.
 * Internal identifiers (package, app id, database and preference names) are not text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrandNameGuardTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val locales = listOf("en", "zh", "zh-TW", "ja", "ko-KR", "ru", "ar")
    // shortcut_target_package is the generated app id the static shortcuts target (an identifier).
    private val allowed = setOf("about_page_licence_body", "shortcut_target_package")

    private fun strings(rString: Class<*>, tag: String): List<Pair<String, String>> {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        val resources = context.createConfigurationContext(config).resources
        return rString.fields.mapNotNull { field ->
            runCatching { field.name to resources.getString(field.getInt(null)) }.getOrNull()
        }
    }

    @Test
    fun `no string in any locale says Rikka`() {
        val found = locales.flatMap { tag ->
            listOf(R.string::class.java, me.rerere.oauth.R.string::class.java)
                .flatMap { strings(it, tag) }
                .filter { (name, value) -> name !in allowed && value.contains("rikka", ignoreCase = true) }
                .map { (name, value) -> "$tag $name: ${value.take(100)}" }
        }
        assertTrue("old name still visible:\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test
    fun `no bundled skill says Rikka`() {
        val assets = context.assets
        fun walk(path: String): List<String> {
            val children = assets.list(path).orEmpty()
            return if (children.isEmpty()) listOf(path) else children.flatMap { walk("$path/$it") }
        }
        val skills = walk("default-skills").filter { it.endsWith(".md") }
        assertTrue("the bundled skills were found", skills.isNotEmpty())
        val found = skills.filter { path ->
            assets.open(path).bufferedReader().use { it.readText().replace("\r\n", "\n") }.contains("rikka", ignoreCase = true)
        }
        assertTrue("old name still in: $found", found.isEmpty())
    }

    @Test
    fun `the launcher name is Axon Agent`() {
        assertEquals("Axon Agent", context.getString(R.string.app_name))
    }
}

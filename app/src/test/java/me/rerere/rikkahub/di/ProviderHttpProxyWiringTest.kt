package me.rerere.rikkahub.di

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C39a (L04-F0) - the named OkHttp clients (codex/grok/gemini) used to be bare
 * builders without the app's proxy selector/authenticator, UA/Accept-Language and request
 * logging: the whole OAuth-provider family silently ignored the in-app proxy and was
 * unusable on proxy-only networks. They must derive from the shared client.
 */
class ProviderHttpProxyWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun source(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")

    @Test
    fun `named oauth clients derive from the shared client`() {
        val src = source()
        for (name in listOf("codex", "grok", "gemini")) {
            assertTrue(
                "named(\"$name\") must derive from the shared client (get<OkHttpClient>().newBuilder())",
                Regex("""single<OkHttpClient>\(named\("$name"\)\)\s*\{\s*get<OkHttpClient>\(\)\.newBuilder\(\)\.build\(\)\s*\}""")
                    .containsMatchIn(src),
            )
        }
    }

    @Test
    fun `the shared client keeps the settings proxy plumbing`() {
        val src = source()
        assertTrue("proxy selector", src.contains("proxySelector(SettingsProxySelector(settingsStore))"))
        assertTrue("proxy authenticator", src.contains("proxyAuthenticator(SettingsProxyAuthenticator(settingsStore))"))
    }

    @Test
    fun `models dev refresh goes through the shared client and its proxy`() {
        // ModelsDevClient() fell back to its own bare client, so the refresh ignored the in-app
        // proxy and failed on proxy-only networks.
        val src = source()
        assertTrue(
            "ModelsDevClient must be built on get<OkHttpClient>().newBuilder()",
            Regex("""single<ModelMetadataSource>\s*\{\s*ModelsDevClient\(\s*get<OkHttpClient>\(\)\.newBuilder\(\)""")
                .containsMatchIn(src),
        )
        assertFalse("bare ModelsDevClient()", src.contains("ModelsDevClient()"))
    }

    @Test
    fun `no named client hides a bare builder again`() {
        val src = source()
        val offenders = Regex("""single<OkHttpClient>\(named\("([a-z0-9-]+)"\)\)\s*\{\s*OkHttpClient\.Builder\(\)""")
            .findAll(src)
            .map { it.groupValues[1] }
            .toList()
        assertFalse("bare builders behind named clients: $offenders", offenders.isNotEmpty())
    }
}

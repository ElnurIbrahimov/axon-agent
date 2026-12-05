package me.rerere.rikkahub.data.ai.net

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-11 security round (P3-2) - first-party endpoints are pinned to HTTPS in the
 * network security config while the base config keeps cleartext for user/LAN endpoints.
 * The required list is a ratchet: new first-party hosts must be added to the XML.
 */
class NetworkConfigPinningTest {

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

    private fun config() = repoFile("app/src/main/res/xml/network_security_config.xml").readText().replace("\r\n", "\n")

    @Test
    fun `base config keeps cleartext for user endpoints, pinned block exists`() {
        val xml = config()
        assertTrue(xml.contains("<base-config cleartextTrafficPermitted=\"true\" />"))
        assertTrue(xml.contains("<domain-config cleartextTrafficPermitted=\"false\">"))
    }

    @Test
    fun `every first-party endpoint is pinned`() {
        val xml = config()
        val required = listOf(
            "api.openai.com", "chatgpt.com", "auth.openai.com",
            "api.anthropic.com", "oauth2.googleapis.com", "accounts.google.com",
            "cloudcode-pa.googleapis.com", "www.googleapis.com",
            "aiplatform.googleapis.com", "generativelanguage.googleapis.com",
            "api.deepseek.com", "api.x.ai", "auth.x.ai", "cli-chat-proxy.grok.com",
            "api.groq.com", "api.mistral.ai", "openrouter.ai", "opencode.ai",
            "api.telegram.org", "huggingface.co", "models.dev",
            "api.open-meteo.com", "geocoding-api.open-meteo.com", "api.rikka-ai.com",
        )
        for (host in required) {
            assertTrue(
                "missing pinned host: " + host,
                xml.contains("<domain includeSubdomains=\"true\">" + host + "</domain>"),
            )
        }
    }

    @Test
    fun `every default-provider base url host is pinned`() {
        val xml = config()
        for (source in listOf(
            "app/src/main/java/me/rerere/rikkahub/data/datastore/DefaultProviders.kt",
        )) {
            val text = repoFile(source).readText().replace("\r\n", "\n")
            val hosts = Regex("baseUrl\\s*=\\s*\"https://([^\"/]+)")
                .findAll(text)
                .map { it.groupValues[1] }
                .toSet()
            for (host in hosts) {
                assertTrue(
                    "$source host not pinned: " + host,
                    xml.contains("<domain includeSubdomains=\"true\">" + host + "</domain>"),
                )
            }
        }
    }

    @Test
    fun `every https host literal in app sources is pinned or allow-listed`() {
        // L12 Top-10 #9 - the per-source checks above pin what they know; this scan is the
        // backstop: any NEW quoted https host literal under app/src/main must be pinned in
        // the XML (covers it or a parent domain) or explicitly allow-listed here as a
        // third-party link the app does not contact programmatically.
        val allowList = setOf(
            // links opened in the browser (docs / download / licence pages)
            "cdimage.ubuntu.com", "github.com", "www.gnu.org",
            // Termux's F-Droid page, opened from Doctor and the install advice
            "f-droid.org",
            // placeholders + local artifact/preview origins (never real network hosts)
            "example.com", "rikkahub.local", "workspace-preview.invalid",
            // appears in a GenerationLoop doc/string only; not a contacted endpoint
            "www.google.com",
        )
        val xml = config()
        val pinned = Regex("<domain includeSubdomains=\\\"true\\\">([a-z0-9.-]+)</domain>")
            .findAll(xml)
            .map { it.groupValues[1] }
            .toSet()
        fun covered(host: String) = pinned.any { p -> host == p || host.endsWith(".$p") }
        val hostRegex = Regex("\"https://([a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+)")
        val offenders = linkedMapOf<String, String>()
        // deep-20 C39d - scan :ai too: its literals (aiplatform / generativelanguage) are
        // first-party endpoints the app contacts directly.
        listOf("app/src/main", "ai/src/main").forEach { root ->
            repoFile(root).walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    hostRegex.findAll(file.readText().replace("\r\n", "\n"))
                        .map { it.groupValues[1].lowercase() }
                        .filter { it !in allowList && !covered(it) }
                        .forEach { host -> offenders.putIfAbsent(host, file.path) }
                }
        }
        assertTrue("unpinned https hosts: $offenders", offenders.isEmpty())
    }

    @Test
    fun `rationale is documented in the file`() {
        val xml = config()
        assertTrue(xml.contains("personal-use"))
        assertTrue(xml.contains("HTTPS"))
    }
}

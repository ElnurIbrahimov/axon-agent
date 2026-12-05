package me.rerere.rikkahub.skills.js

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 6.3 pins: `allowed_hosts:` frontmatter parsing (inline + block list forms) and
 * the runner wiring that hard-refuses undeclared hosts when a list is declared.
 */
class JsSkillAllowedHostsTest {

    @Test
    fun `inline comma list is parsed`() {
        val md = "---\nname: x\nallowed_hosts: api.example.com, cdn.example.com\n---\nbody"
        assertEquals(setOf("api.example.com", "cdn.example.com"), parseAllowedHosts(md))
    }

    @Test
    fun `yaml block list is parsed`() {
        val md = "---\nname: x\nallowed_hosts:\n  - api.example.com\n  - cdn.example.com\n---\nbody"
        assertEquals(setOf("api.example.com", "cdn.example.com"), parseAllowedHosts(md))
    }

    @Test
    fun `bracketed and quoted forms are normalized`() {
        val md = "---\nallowed_hosts: [\"A.example\", 'b.example']\n---\n"
        assertEquals(setOf("a.example", "b.example"), parseAllowedHosts(md))
    }

    @Test
    fun `crlf frontmatter is handled`() {
        val md = "---\r\nname: x\r\nallowed_hosts: a.example\r\n---\r\nbody"
        assertEquals(setOf("a.example"), parseAllowedHosts(md))
    }

    @Test
    fun `absent declaration returns null`() {
        assertNull(parseAllowedHosts("---\nname: x\n---\nbody"))
        assertNull(parseAllowedHosts("no frontmatter at all"))
    }

    @Test
    fun `runner blocks undeclared hosts when a list is declared`() {
        val src = File("src/main/java/me/rerere/rikkahub/skills/js/JsSkillRunner.kt").readText().replace("\r\n", "\n")
        assertTrue("interceptor must consult allowedHosts", src.contains("allowedHosts != null"))
        assertTrue("blocked requests must be an explicit 403", src.contains("Blocked by allowed_hosts"))
    }

    @Test
    fun `secret-bearing calls require an allowlist at the tool layer`() {
        val src = File("src/main/java/me/rerere/rikkahub/skills/js/RunJsTool.kt").readText().replace("\r\n", "\n")
        assertNotNull("guard must exist", Regex("allowed_hosts_required").find(src))
        assertTrue(
            "the guard must fire when a secret_key is present",
            src.contains("if (secretKey != null && allowedHosts == null)"),
        )
    }
}

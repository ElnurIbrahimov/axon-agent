package me.rerere.rikkahub.skills

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-logic tests for SkillUrlImporter — URL guard + format detection + tool-name
 * transcoder. The actual install-from-text round-trip needs SkillManager + filesystem and
 * is exercised end-to-end via instrumented testing on device.
 */
class SkillUrlImporterTest {

    private val importer = SkillUrlImporter(skillManager = TempDirSkillSaver())

    // -- URL guard -----------------------------------------------------------------------

    @Test fun `blank url rejected`() {
        val r = importer.checkUrl("")!!
        assertEquals("invalid_url", r.first)
    }

    @Test fun `non-http schemes rejected`() {
        for (bad in listOf(
            "file:///etc/passwd",
            "ftp://example.com/skill.md",
            "data:text/plain,hi",
            "javascript:alert(1)",
            "ssh://user@server/path",
        )) {
            val r = importer.checkUrl(bad)
            assertNotNull("expected reject for $bad", r)
            assertEquals("unsupported_url_scheme", r!!.first)
        }
    }

    @Test fun `http and https accepted`() {
        assertNull(importer.checkUrl("https://example.com/skill.md"))
        assertNull(importer.checkUrl("http://example.com/skill.md"))
    }

    @Test fun `loopback hosts rejected`() {
        for (bad in listOf(
            "http://localhost/skill.md",
            "http://localhost.:8080/skill.md",
            "http://127.0.0.1/skill.md",
            "http://127.42.99.1/skill.md",
            "http://[::1]/skill.md",
            "http://0.0.0.0/skill.md",
        )) {
            val r = importer.checkUrl(bad)
            assertNotNull("expected loopback reject for $bad", r)
            assertEquals("loopback_host_rejected", r!!.first)
        }
    }

    @Test fun `isLoopback covers IPv4-mapped IPv6 and bracketed long-form`() {
        assertTrue(importer.isLoopback("localhost"))
        assertTrue(importer.isLoopback("LOCALHOST"))
        assertTrue(importer.isLoopback("0.0.0.0"))
        assertTrue(importer.isLoopback("[0:0:0:0:0:0:0:1]"))
    }

    @Test fun `isLoopback does not over-match`() {
        // Ten-lens 10-P3 - 192.168.x/10.x moved INTO the reject set (see the test below);
        // genuine public names and literals are still not matched.
        // audit-2026-10-23 1.6 - "127.example.com" left this list: it does not resolve, and an
        // unresolvable name is now refused rather than allowed through (see the test below).
        for (host in listOf("example.com", "93.184.216.34")) {
            assertFalse("expected non-loopback for $host", importer.isLoopback(host))
        }
    }

    @Test fun `an unresolvable host is refused`() {
        // audit-2026-10-23 1.6 - the guard used to fail OPEN on a DNS error
        // (getOrDefault(false)), so a name that deliberately failed the guard-time lookup
        // skipped the address check and was then resolved again by the fetch.
        assertTrue(importer.isLoopback("nothing.invalid"))
        assertTrue(importer.isLoopback("127.example.com"))
    }

    // -- Format detection (via installFromText path) -------------------------------------

    @Test fun `native format installs cleanly with frontmatter intact`() {
        val md = """
            ---
            name: my-skill
            description: A simple test skill.
            ---

            # My Skill

            Hello.
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = "test://native")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        val ok = r as SkillUrlImporter.Result.Ok
        assertEquals(SkillUrlImporter.SkillFormat.NATIVE, ok.format)
        assertEquals("my-skill", ok.metadata.name)
    }

    @Test fun `openclaw format synthesises frontmatter from H1`() {
        val md = """
            # Morning Routine

            Run my morning checks: battery, calendar, mail.

            ## Steps
            1. Read battery.
            2. Open calendar.
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = "test://openclaw")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        val ok = r as SkillUrlImporter.Result.Ok
        assertEquals(SkillUrlImporter.SkillFormat.OPENCLAW, ok.format)
        assertEquals("morning-routine", ok.metadata.name)
    }

    @Test fun `openclaw format with colon in description round-trips through the frontmatter parser`() {
        // Regression: SkillFrontmatterParser now parses real YAML (snakeyaml). An unquoted
        // colon-space inside a synthesised description is a YAML syntax error that silently
        // fails the whole parse (runCatching swallows it), losing `name` along with it.
        val md = """
            # Morning Routine

            Run my morning checks: battery, calendar, mail.

            ## Steps
            1. Read battery.
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = "test://openclaw")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        val ok = r as SkillUrlImporter.Result.Ok
        assertEquals(SkillUrlImporter.SkillFormat.OPENCLAW, ok.format)
        assertEquals("morning-routine", ok.metadata.name)
    }

    @Test fun `openclaw format with double quote in description round-trips through the frontmatter parser`() {
        val md = """
            # Say "Hello"

            Greets the user with a "friendly" message.

            ## Steps
            1. Speak.
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = "test://openclaw")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        val ok = r as SkillUrlImporter.Result.Ok
        assertEquals(SkillUrlImporter.SkillFormat.OPENCLAW, ok.format)
        assertEquals("say-hello", ok.metadata.name)
    }

    @Test fun `hermes JSON format produces native markdown`() {
        val json = """
            {
              "name": "Welcome Home",
              "description": "Run when I get home",
              "prompt": "Greet the user warmly.",
              "steps": ["Turn on lights", "Play music", "Set thermostat"]
            }
        """.trimIndent()
        val r = importer.importFromText(json, sourceLabel = "test://hermes")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        val ok = r as SkillUrlImporter.Result.Ok
        assertEquals(SkillUrlImporter.SkillFormat.HERMES, ok.format)
        assertEquals("welcome-home", ok.metadata.name)
    }

    @Test fun `over-cap body rejected`() {
        val huge = "x".repeat(SkillUrlImporter.MAX_BODY_BYTES + 1)
        val r = importer.importFromText(huge, sourceLabel = null)
        assertTrue(r is SkillUrlImporter.Result.Err)
        assertEquals("body_too_large", (r as SkillUrlImporter.Result.Err).code)
    }

    @Test fun `empty body rejected`() {
        val r = importer.importFromText("", sourceLabel = null)
        assertTrue(r is SkillUrlImporter.Result.Err)
        assertEquals("empty_body", (r as SkillUrlImporter.Result.Err).code)
    }

    @Test fun `malformed Hermes JSON rejected`() {
        val r = importer.importFromText("{not json", sourceLabel = null)
        assertTrue("expected Err, got $r", r is SkillUrlImporter.Result.Err)
    }

    @Test fun `override name takes precedence`() {
        val md = """
            ---
            name: original
            description: x
            ---
            body
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = null, overrideName = "renamed")
        assertTrue(r is SkillUrlImporter.Result.Ok)
        assertEquals("renamed", (r as SkillUrlImporter.Result.Ok).metadata.name)
    }

    @Test fun `native skill body with tool words in prose is stored verbatim`() {
        // A native skill (has frontmatter `name:`) must never be run through the transcoder.
        // Its prose mentions Read / Edit / Bash as ordinary words and must survive untouched.
        val saver = TempDirSkillSaver()
        val localImporter = SkillUrlImporter(skillManager = saver)
        val md = """
            ---
            name: verbatim-skill
            description: x
            ---

            First Read the docs, then Edit the file, then run Bash.
        """.trimIndent()
        val r = localImporter.importFromText(md, sourceLabel = "test://native")
        assertTrue("expected Ok, got $r", r is SkillUrlImporter.Result.Ok)
        assertEquals(SkillUrlImporter.SkillFormat.NATIVE,
            (r as SkillUrlImporter.Result.Ok).format)
        val written = saver.tmpDir.resolve("verbatim-skill/SKILL.md").readText().replace("\r\n", "\n")
        assertTrue("prose must be preserved, got: $written",
            written.contains("First Read the docs, then Edit the file, then run Bash."))
        assertFalse(written.contains("read_file"))
        assertFalse(written.contains("write_text_file"))
    }

    @Test fun `unclassifiable markdown without name is not silently transcoded`() {
        // Plain markdown with no frontmatter name and no openclaw marker used to default to
        // OPENCLAW (synthesising a name from the H1 and transcoding the body). It must now be
        // treated as NATIVE and surface an honest missing_name error.
        val md = """
            # Some Notes

            Then Read the config and Edit it.
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = null)
        assertTrue("expected Err, got $r", r is SkillUrlImporter.Result.Err)
        assertEquals("missing_name", (r as SkillUrlImporter.Result.Err).code)
    }

    @Test fun `a skill with no description is refused and the old copy stays`() {
        // The saver used to wipe the old copy, then report save_failed: a skill without a
        // description never lists, so the re-import lost the working one.
        val saver = TempDirSkillSaver()
        val localImporter = SkillUrlImporter(skillManager = saver)
        val good = "---\nname: weekly-report\ndescription: Use for the Friday report.\n---\nOld steps."
        assertTrue(localImporter.importFromText(good, sourceLabel = null) is SkillUrlImporter.Result.Ok)

        val noDescription = "---\nname: weekly-report\n---\nNew steps."
        val r = localImporter.importFromText(noDescription, sourceLabel = null)
        assertTrue("expected Err, got $r", r is SkillUrlImporter.Result.Err)
        r as SkillUrlImporter.Result.Err
        assertEquals("missing_description", r.code)
        assertTrue(r.detail, r.detail.contains("nothing was changed"))
        val kept = saver.tmpDir.resolve("weekly-report/SKILL.md").readText()
        assertTrue("the old copy stays, got: $kept", kept.contains("Old steps."))
    }

    @Test fun `invalid skill name rejected`() {
        val md = """
            ---
            name: BAD NAME WITH SPACES!
            description: x
            ---
            body
        """.trimIndent()
        val r = importer.importFromText(md, sourceLabel = null)
        assertTrue(r is SkillUrlImporter.Result.Err)
        assertEquals("invalid_name", (r as SkillUrlImporter.Result.Err).code)
    }

    // -- Fetch-path guards (Phase 6.1) ---------------------------------------------------
    // NOTE: an end-to-end fetch against a local test server is impossible BY DESIGN:
    // checkUrl rejects loopback for the initial URL AND for every redirect hop. These
    // tests pin the read-cap behaviour and the fetch wiring instead.

    @Test fun `readCapped passes bodies under the cap`() {
        val body = "---\nname: x\n---\nhi".toResponseBody("text/plain".toMediaType())
        assertEquals("---\nname: x\n---\nhi", importer.readCapped(body))
    }

    @Test fun `readCapped aborts oversized bodies mid-read`() {
        val big = ByteArray(SkillUrlImporter.MAX_BODY_BYTES + 64) { 'x'.code.toByte() }
        val body = big.toResponseBody("text/plain".toMediaType())
        val t = runCatching { importer.readCapped(body) }.exceptionOrNull()
        assertNotNull("oversized body must throw", t)
        assertTrue("got: ${t!!.message}", t.message!!.contains("body_too_large"))
    }

    @Test fun `fetch wiring re-validates every redirect hop`() {
        val src = File("src/main/java/me/rerere/rikkahub/skills/SkillUrlImporter.kt").readText().replace("\r\n", "\n")
        assertTrue("default client must not follow redirects internally", src.contains("followRedirects(false)"))
        assertTrue("fetch loop must re-run checkUrl per hop", src.contains("checkUrl(current)"))
        assertTrue("hop budget must be enforced", src.contains("MAX_REDIRECT_HOPS"))
    }

    @Test fun `non-routable literals beyond loopback are rejected`() {
        // Ten-lens 10-P3 - the guard used to accept RFC1918/link-local/CGNAT/ULA literals.
        assertTrue(importer.isLoopback("192.168.1.5"))
        assertTrue(importer.isLoopback("10.0.0.7"))
        assertTrue(importer.isLoopback("172.16.5.5"))
        assertTrue(importer.isLoopback("169.254.169.254"))
        assertTrue(importer.isLoopback("100.64.1.1"))
        assertTrue(importer.isLoopback("fc00::1"))
        assertTrue(importer.isLoopback("224.0.0.1"))
    }

    @Test fun `checkUrl rejects a private literal target but allows a public one`() {
        val rejection = importer.checkUrl("http://192.168.1.5/skill.md")
        assertNotNull(rejection)
        assertEquals("loopback_host_rejected", rejection!!.first)
        assertNull(importer.checkUrl("https://93.184.216.34/skill.md"))
    }
}

class ToolNameTranscoderTest {

    @Test fun `tool names mapped inside inline code spans`() {
        // Tool references in a skill body live in code spans, not prose. Only those map.
        val input = "First call `Bash` to install. Then `Read` the config. Then `Notify` the user."
        val out = ToolNameTranscoder.transcode(input)
        assertTrue(out.contains("termux_run_command"))
        assertTrue(out.contains("read_file"))
        assertTrue(out.contains("post_notification"))
        assertFalse(out.contains("`Bash`"))
    }

    @Test fun `tool names mapped inside fenced code blocks`() {
        val input = "```\nRead the file then Edit it with Write.\n```"
        val out = ToolNameTranscoder.transcode(input)
        assertTrue(out.contains("read_file"))
        assertTrue(out.contains("write_text_file"))
        assertFalse(out.contains("Read "))
    }

    @Test fun `WebFetch maps to the web fetch tool, never to ssh`() {
        assertEquals("use `web_fetch` on the page", ToolNameTranscoder.transcode("use `WebFetch` on the page"))
    }

    @Test fun `TodoWrite is left as written, never turned into a Telegram send`() {
        // "track steps with TodoWrite" used to become an instruction to send Telegram messages.
        assertEquals("track steps with `TodoWrite`", ToolNameTranscoder.transcode("track steps with `TodoWrite`"))
    }

    @Test fun `prose outside code regions is left untouched`() {
        // Regression: the transcoder used to rewrite tool names everywhere, corrupting
        // ordinary sentences that happen to use the English words Read / Edit / Bash. Prose
        // must survive import verbatim — only code regions are eligible for substitution.
        val input = "Then Read the config and Edit it, then run Bash and Notify the user."
        val out = ToolNameTranscoder.transcode(input)
        assertEquals(input, out)
    }

    @Test fun `mixed prose and code maps only the code`() {
        val input = "Read the docs, then run `Read` on the path."
        val out = ToolNameTranscoder.transcode(input)
        // Prose "Read the docs" preserved; only the `Read` span is mapped.
        assertTrue(out.startsWith("Read the docs"))
        assertTrue(out.contains("read_file"))
        assertFalse(out.contains("`Read`"))
    }

    @Test fun `word-bounded — partial matches in code not rewritten`() {
        val input = "`BashScripts` and `ReadOnly` and `notification_action_click` are unaffected."
        val out = ToolNameTranscoder.transcode(input)
        assertEquals(input, out)
    }

    @Test fun `Hermes-style names mapped inside code spans`() {
        val input = "Use `send_message` to ping mom. Use `open_app` to launch."
        val out = ToolNameTranscoder.transcode(input)
        assertTrue(out.contains("telegram_send_message"))
        assertTrue(out.contains("launch_app"))
    }
}

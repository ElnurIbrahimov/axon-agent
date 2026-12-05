package me.rerere.rikkahub.skills.js

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * `resolveSkillWebviewUrl` guards what a JS skill can surface as an "Open in browser" card.
 * Relative paths AND absolute `file://` URLs must canonicalize inside the skill directory, and
 * the page is served from the skill's own https origin - never as file://. A file:// page in the
 * browser needed file-from-file access, which let a skill's page read any app-private file
 * (the chat database, DataStore) and send it off.
 */
class SkillWebviewUrlTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `http https and data urls pass through unchanged`() {
        val skillDir = tmp.newFolder("skill")
        val script = File(skillDir, "main.js")
        assertEquals("https://example.com/x", resolveSkillWebviewUrl("https://example.com/x", script, skillDir))
        assertEquals("http://example.com/x", resolveSkillWebviewUrl("http://example.com/x", script, skillDir))
        assertEquals("data:text/html,hi", resolveSkillWebviewUrl("data:text/html,hi", script, skillDir))
    }

    private fun origin(skillDir: File) = "https://${JsSkillRunner.skillOriginHost(skillDir.name)}/skill/"

    @Test
    fun `relative path inside the skill dir resolves to the skill's own origin`() {
        val skillDir = tmp.newFolder("skill")
        val script = File(skillDir, "main.js").apply { writeText("") }
        File(skillDir, "page.html").apply { writeText("") }

        val out = resolveSkillWebviewUrl("page.html", script, skillDir)

        assertEquals("${origin(skillDir)}page.html", out)
    }

    @Test
    fun `a sibling folder path keeps its query`() {
        // The virtual-piano shape: scripts/index.js returns ../assets/ui.html?v=<time>.
        val skillDir = tmp.newFolder("piano")
        val script = File(File(skillDir, "scripts").apply { mkdirs() }, "index.js").apply { writeText("") }
        File(File(skillDir, "assets").apply { mkdirs() }, "ui.html").apply { writeText("") }

        val out = resolveSkillWebviewUrl("../assets/ui.html?v=7", script, skillDir)

        assertEquals("${origin(skillDir)}assets/ui.html?v=7", out)
    }

    @Test
    fun `relative traversal outside the skill dir is rejected`() {
        val skillDir = tmp.newFolder("skill")
        val script = File(skillDir, "main.js")

        assertNull(resolveSkillWebviewUrl("../secrets.txt", script, skillDir))
    }

    @Test
    fun `absolute file url OUTSIDE the skill dir is rejected`() {
        val skillDir = tmp.newFolder("skill")
        val script = File(skillDir, "main.js")
        val outside = tmp.newFile("outside.html")

        assertNull(resolveSkillWebviewUrl("file://${outside.canonicalPath}", script, skillDir))
    }

    @Test
    fun `absolute file url INSIDE the skill dir is allowed`() {
        val skillDir = tmp.newFolder("skill")
        val script = File(skillDir, "main.js")
        val page = File(skillDir, "page.html").apply { writeText("") }

        val out = resolveSkillWebviewUrl("file://${page.canonicalPath}", script, skillDir)

        assertEquals("${origin(skillDir)}page.html", out)
    }
}

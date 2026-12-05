package me.rerere.rikkahub.browser

import me.rerere.rikkahub.skills.js.JsSkillRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Skill pages are served to the in-app browser from each skill's own https origin, so the
 * browser never needs file access (which let a skill page read the app's private files).
 */
class SkillPageServingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `a request to a skill's origin is served from that skill's folder`() {
        val root = tmp.newFolder("skills")
        val piano = File(root, "virtual-piano").apply { mkdirs() }
        File(root, "qr-code").mkdirs()

        assertEquals(piano, skillDirForHost(root, JsSkillRunner.skillOriginHost("virtual-piano")))
        assertNull(skillDirForHost(root, "evil.appassets.androidplatform.net"))
    }

    @Test
    fun `an old file link to a skill page opens on the skill's origin`() {
        val root = tmp.newFolder("skills")
        val page = File(File(root, "virtual-piano/assets").apply { mkdirs() }, "ui.html").apply { writeText("") }

        val converted = skillPageUrlFromFileUrl("file://${page.canonicalPath}?v=3", root)

        assertEquals(
            "https://${JsSkillRunner.skillOriginHost("virtual-piano")}/skill/assets/ui.html?v=3",
            converted,
        )
    }

    @Test
    fun `a file link outside the skills folder is not converted`() {
        val root = tmp.newFolder("skills")
        val db = tmp.newFile("chat.db")
        assertNull(skillPageUrlFromFileUrl("file://${db.canonicalPath}", root))
    }
}

package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4.4 pins. The egress tools (telegram send_photo / send_document, ssh_upload) read
 * an arbitrary local file and ship it off-device; set_wallpaper decodes an arbitrary local
 * image. All of them must route through the same path-safety floor as the file tools —
 * previously the guard simply did not exist on these paths (audit R06/R04).
 */
class PathGuardConsumersTest {

    private val localDir = "src/main/java/me/rerere/rikkahub/data/ai/tools/local"

    private fun read(path: String): String {
        val f = File(path)
        assertTrue("missing source file: $path", f.exists())
        return f.readText().replace("\r\n", "\n")
    }

    @Test
    fun `both telegram egress tools route through egressPathRefusal`() {
        val src = read("$localDir/TelegramTool.kt")
        val calls = Regex("egressPathRefusal\\(path\\)").findAll(src).count()
        assertTrue("expected send_photo AND send_document to guard their path (found $calls)", calls == 2)
        assertTrue(
            "egress tools must not re-implement the guard inline",
            !src.contains("PathSafetyGuard"),
        )
    }

    @Test
    fun `ssh upload routes through egressPathRefusal`() {
        val src = read("$localDir/SshSftpTool.kt")
        assertTrue(
            "ssh_upload must guard its local path",
            src.contains("egressPathRefusal(localPath)"),
        )
        assertTrue(
            "ssh tools must not re-implement the guard inline",
            !src.contains("PathSafetyGuard"),
        )
    }

    @Test
    fun `set wallpaper runs the path guard`() {
        val src = read("$localDir/SetWallpaperTool.kt")
        assertTrue(src.contains("PathSafetyGuard.check(path)"))
    }

    @Test
    fun `egress refusal returns the standard path_blocked envelope`() {
        val refusal = egressPathRefusal("photos/../hidden.preferences_pb")
        assertNotNull(refusal)
        assertTrue(refusal!!.first().text.contains("path_blocked"))
    }

    @Test
    fun `egress refusal catches null bytes and empty paths`() {
        assertNotNull(egressPathRefusal("photos/bad\u0000name.jpg"))
        assertNotNull(egressPathRefusal(""))
    }

    @Test
    fun `clean egress paths pass the floor`() {
        assertNull(egressPathRefusal("photos/vacation.jpg"))
    }
}

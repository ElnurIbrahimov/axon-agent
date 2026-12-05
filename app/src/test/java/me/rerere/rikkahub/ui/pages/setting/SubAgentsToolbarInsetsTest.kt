package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Straggler of the cda85188 custom-bottom-bar bug class: the sub-agents floating toolbar sits
 * in an overlay inside AppPage, which marks the system bars as consumed, so
 * navigationBarsPadding() would pad nothing. Without the page padding's bottom it lands inside
 * the 3-button nav band on the maintainer's own test device.
 */
class SubAgentsToolbarInsetsTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the floating toolbar clears the navigation bar band`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSubAgentsPage.kt").readText().replace("\r\n", "\n")
        assertTrue("toolbar offset anchor missing", src.contains(".offset(y = -ScreenOffset)"))
        assertTrue(
            "toolbar must take the page padding's bottom",
            src.contains(".padding(padding.only(bottom = true))"),
        )
    }
}

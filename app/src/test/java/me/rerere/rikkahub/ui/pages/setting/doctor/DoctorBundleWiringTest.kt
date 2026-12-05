package me.rerere.rikkahub.ui.pages.setting.doctor

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Doctor diagnostic-bundle export: the screen offers the share action, the
 * ViewModel builds the bundle through the shared BugReportBuilder with a doctor.txt
 * extra entry, and the strings exist in both locales.
 */
class DoctorBundleWiringTest {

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

    @Test
    fun `doctor screen shares the bundle via fileprovider`() {
        val screen = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/doctor/DoctorScreen.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(screen.contains("vm.buildBundle()"))
        assertTrue(screen.contains("FileProvider.getUriForFile"))
        assertTrue(screen.contains("\"\${ctx.packageName}.fileprovider\""))
        assertTrue(screen.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(screen.contains("R.string.setting_page_doctor_export_bundle"))
    }

    @Test
    fun `doctor view model builds the bundle with the doctor entry`() {
        val vm = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/doctor/DoctorViewModel.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(vm.contains("bugReportBuilder: me.rerere.rikkahub.reliability.BugReportBuilder"))
        assertTrue(vm.contains("bugReportBuilder.build(extraEntries = mapOf(\"doctor.txt\" to buildReport()))"))
    }

    @Test
    fun `export strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            assertTrue("$locale missing bundle label", strings.contains("name=\"setting_page_doctor_export_bundle\""))
            assertTrue("$locale missing failure label", strings.contains("name=\"setting_page_doctor_export_failed\""))
        }
    }
}

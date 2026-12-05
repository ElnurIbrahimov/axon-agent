package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C20c - secondary-surface honesty pins: failed loads surface as errors with
 * retry (they used to spin forever or render as empty), first emissions gate the empty
 * states, and the surfaces read REAL settings rather than the dummy placeholder.
 */
class SurfaceErrorStatesTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `stats loads real settings and surfaces failures with retry`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/stats/StatsVM.kt").readText().replace("\r\n", "\n")
        assertTrue("real settings read", vm.contains("settingsFlowRaw.first()"))
        assertFalse("no dummy placeholder reads", vm.contains("settingsStore.settingsFlow.value"))
        assertTrue(vm.contains("val error"))
        assertTrue(vm.contains("fun retry()"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/stats/StatsPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("R.string.stats_load_failed"))
        assertTrue(page.contains("vm.retry()"))
    }

    @Test
    fun `favorites gate the empty state on the first emission`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/favorite/FavoriteVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("SharingStarted.Eagerly, null"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/favorite/FavoritePage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("favorites == null"))
    }

    @Test
    fun `recap surfaces load failures instead of an empty month`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/timeline/RecapVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("_error.value = true"))
        assertTrue(vm.contains("fun retry()"))
        val sheet = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/timeline/RecapSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("R.string.recap_load_failed"))
        assertTrue(sheet.contains("vm.retry()"))
    }
}

package me.rerere.rikkahub.ui.pages.artifact

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the artifact delete-undo contract (UI-15): the VM captures the revision chain
 * before deleting and can re-insert it; the screen offers the undo action and surfaces
 * delete/rename failures instead of dropping them silently.
 */
class ArtifactUndoWiringTest {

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
    fun `view model captures the chain before delete and can restore it`() {
        val vm = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactVM.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun delete(id: String, onResult: (List<ArtifactEntity>?, Throwable?) -> Unit)"))
        assertTrue(vm.contains("fun restoreChain(rows: List<ArtifactEntity>)"))
        assertTrue(vm.contains("artifactRepository.chainOf(id)"))
    }

    @Test
    fun `repository and dao expose the batch restore path`() {
        val repo = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/repository/ArtifactRepository.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(repo.contains("suspend fun restoreChain(rows: List<ArtifactEntity>)"))
        val dao = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/db/dao/ArtifactDAO.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(dao.contains("suspend fun upsertAll(artifacts: List<ArtifactEntity>)"))
    }

    @Test
    fun `delete removes the whole chain and bulk cleanup captures for undo`() {
        val vm = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactVM.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue("whole-chain delete", vm.contains("chain.forEach { artifactRepository.delete(it.id) }"))
        assertTrue("bulk cleanup", vm.contains("suspend fun deleteAllUnpinned(): List<ArtifactEntity>"))
    }

    @Test
    fun `screen offers undo and surfaces failures`() {
        val screen = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/artifact/ArtifactPage.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(screen.contains("vm.restoreChain(chain)"))
        assertTrue(screen.contains("SnackbarResult.ActionPerformed"))
        assertTrue(screen.contains("SnackbarDuration.Long"))
        assertTrue(screen.contains("R.string.artifact_delete_failed"))
        assertTrue(screen.contains("R.string.artifact_rename_failed"))
    }
}

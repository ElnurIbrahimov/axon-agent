package me.rerere.rikkahub.ui.pages.extensions.skills

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F6 - pins the import-safety contract: the GitHub path is bounded (files,
 * per-file bytes, total bytes, depth, listing size), both import paths carry BYTES so
 * binary assets survive, and every install path runs the shared skill-name gate. Behavior
 * lives behind URL I/O and a ViewModel, so the wires are pinned at source level.
 */
class SkillImportCapsTest {

    private fun file(rel: String) = java.io.File(rel).readText().replace("\r\n", "\n")

    // The GitHub folder walker moved out of the page's ViewModel so the agent's install tool can
    // use it too (SkillGitHubImporter); the caps moved with it.
    @Test
    fun `github import is bounded`() {
        val walker = file("src/main/java/me/rerere/rikkahub/skills/SkillGitHubImporter.kt")
        assertTrue(walker.contains("SKILL_IMPORT_MAX_FILES = 200"))
        assertTrue(walker.contains("SKILL_IMPORT_MAX_TOTAL_BYTES = 20L * 1024 * 1024"))
        assertTrue(walker.contains("SKILL_IMPORT_MAX_FILE_BYTES = 2L * 1024 * 1024"))
        assertTrue(walker.contains("SKILL_IMPORT_MAX_DEPTH = 6"))
        assertTrue(walker.contains("downloadBytes(downloadUrl, SKILL_IMPORT_MAX_FILE_BYTES)"))
        assertTrue(walker.contains("if (result.size > SKILL_IMPORT_MAX_FILES)"))
        assertTrue(walker.contains("if (depth > SKILL_IMPORT_MAX_DEPTH)"))
    }

    @Test
    fun `github import is binary-safe and name-gated`() {
        val walker = file("src/main/java/me/rerere/rikkahub/skills/SkillGitHubImporter.kt")
        assertTrue(walker.contains("val fileContents = LinkedHashMap<String, ByteArray>()"))
        assertTrue(walker.contains("skillManager.saveSkillFileBytesAtomically(name, fileContents)"))
        assertTrue(walker.contains("if (!isValidSkillName(name))"))
    }

    @Test
    fun `github import checks SKILL md before it downloads or saves anything`() {
        // A refused skill (no description, no name, a bad name) must leave the installed copy alone.
        val walker = file("src/main/java/me/rerere/rikkahub/skills/SkillGitHubImporter.kt")
        val importFolder = walker.substringAfter("private fun importFolder(").substringBefore("\n    private fun ")
        val gate = importFolder.indexOf("skillFolderRefusal(skillMdContent)?.let { return Result.Err(it) }")
        val download = importFolder.indexOf("downloadBytes(downloadUrl, SKILL_IMPORT_MAX_FILE_BYTES)")
        val save = importFolder.indexOf("skillManager.saveSkillFileBytesAtomically(name, fileContents)")
        assertTrue("the gate runs in importFolder", gate >= 0)
        assertTrue("before the folder's files are downloaded", gate < download)
        assertTrue("and before the folder is swapped", download < save)
    }

    @Test
    fun `zip import carries bytes and runs the name gate`() {
        val vm = file("src/main/java/me/rerere/rikkahub/ui/pages/extensions/skills/SkillsVM.kt")
        assertTrue(vm.contains("files[rel] = f.readBytes()"))
        assertTrue(vm.contains("installExtractedZipSkill(skillRoot.getOrThrow(), skillManager::saveSkillFileBytesAtomically)"))
        assertTrue(vm.contains("return if (save(skillName, files))"))
        assertTrue(vm.contains("return false to \"skill_import_invalid_name\""))
    }

    @Test
    fun `shared name gate lives at file level so all importers can use it`() {
        val importer = file("src/main/java/me/rerere/rikkahub/skills/SkillUrlImporter.kt")
        assertTrue(importer.contains("internal fun isValidSkillName(name: String): Boolean"))
        assertTrue(importer.contains("name.length in 1..MAX_SKILL_NAME_CHARS"))
    }

    @Test
    fun `skill listing enforces the SKILL-md size cap`() {
        val manager = file("src/main/java/me/rerere/rikkahub/data/files/SkillManager.kt")
        assertTrue(manager.contains("if (skillFile.length() > MAX_SKILL_FILE_BYTES) {"))
    }
}

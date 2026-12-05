package me.rerere.rikkahub.data.forge

import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import java.io.File

/**
 * Phase 2 - every replaced version of a skill is kept under `skills/.versions/<name>/v<N>`,
 * so an improvement (or any replace) is one tap to undo. The live skill's version is the
 * `version:` line of its SKILL.md (1 when absent).
 */
object ForgeVersions {

    private fun root(skillManager: SkillManager, name: String): File =
        File(File(skillManager.getSkillsDir(), ".versions"), name)

    /** The live skill's version number. */
    fun currentVersion(skillManager: SkillManager, name: String): Int {
        val text = skillManager.getSkillDir(name)?.resolve("SKILL.md")?.takeIf { it.isFile }?.readText() ?: return 1
        return SkillFrontmatterParser.parse(text)["version"]?.trim()?.toIntOrNull() ?: 1
    }

    /** Saved versions, newest first. */
    fun saved(skillManager: SkillManager, name: String): List<Int> =
        root(skillManager, name).listFiles().orEmpty()
            .mapNotNull { dir -> dir.name.removePrefix("v").toIntOrNull()?.takeIf { dir.isDirectory } }
            .sortedDescending()

    /** Copies the live skill aside before it is replaced. False when there is nothing to keep. */
    fun snapshot(skillManager: SkillManager, name: String): Boolean {
        val live = skillManager.getSkillDir(name)?.takeIf { it.isDirectory } ?: return false
        val target = File(root(skillManager, name), "v${currentVersion(skillManager, name)}")
        target.deleteRecursively()
        return live.copyRecursively(target, overwrite = true)
    }

    /**
     * Puts the newest saved version back as the live skill and drops that copy. Returns the
     * restored version, or null when there is none.
     */
    fun rollback(skillManager: SkillManager, name: String): Int? {
        val version = saved(skillManager, name).firstOrNull() ?: return null
        val dir = File(root(skillManager, name), "v$version")
        val files = dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path.replace('\\', '/') to it.readBytes() }
        if (files.isEmpty() || !skillManager.saveSkillFileBytesAtomically(name, files)) return null
        dir.deleteRecursively()
        return version
    }
}

/** The declared tool list of a skill's SKILL.md (`allowed_tools: a, b`). */
fun allowedToolsOf(skillMd: String): List<String> =
    SkillFrontmatterParser.parse(skillMd)["allowed_tools"].orEmpty()
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }

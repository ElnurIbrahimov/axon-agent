package me.rerere.rikkahub.data.forge

import android.content.Context
import java.io.File
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Forge round - file staging for skill-factory proposals. No Room migration: a proposal
 * is a directory under `<files>/forge/pending/<id>/` holding `proposal.json` plus a
 * `skill/` tree (SKILL.md + extras) that only reaches the live skills directory after the
 * user approves it. Decided proposals are recorded (bounded) in `forge/history.json`.
 *
 * The pending tree is deliberately NOT part of backups (drafts are regenerable); once a
 * skill is approved it lands in `filesDir/skills` which IS backed up.
 *
 * Every function has a `File`-root core (unit-testable in plain JVM) plus a `Context`
 * convenience that binds the root to `context.filesDir`. Failure paths return
 * false/null/empty; callers log with their own context.
 */
object ForgeStore {

    private const val HISTORY_LIMIT = 50
    private const val MAX_SKILL_FILES = 40
    private const val MAX_SKILL_FILE_BYTES = 128 * 1024
    private const val MAX_SKILL_TOTAL_BYTES = 512 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    // ---------- Context conveniences ----------

    fun saveProposal(context: Context, proposal: ForgeProposal, skillFiles: Map<String, String>): Boolean =
        saveProposal(context.filesDir, proposal, skillFiles)

    fun listPending(context: Context): List<ForgeProposal> = listPending(context.filesDir)

    fun readSkillFiles(context: Context, id: String): Map<String, String> =
        readSkillFiles(context.filesDir, id)

    fun removePending(context: Context, id: String): Boolean = removePending(context.filesDir, id)

    fun recordHistory(context: Context, proposal: ForgeProposal) = recordHistory(context.filesDir, proposal)

    fun history(context: Context): List<ForgeProposal> = history(context.filesDir)

    // ---------- File-root core ----------

    fun forgeDir(filesRoot: File): File = File(filesRoot, "forge")

    fun pendingDir(filesRoot: File): File = File(forgeDir(filesRoot), "pending")

    fun proposalDir(filesRoot: File, id: String): File = File(pendingDir(filesRoot), id)

    fun stagingSkillDir(filesRoot: File, id: String): File = File(proposalDir(filesRoot, id), "skill")

    /** True for ids we generated ourselves (uuid-ish); guards every path built from an id. */
    internal fun isSafeId(id: String): Boolean = id.matches(Regex("[a-f0-9\\-]{8,64}"))

    /** True for relative skill-file paths a bundle may carry (mirrors the importer rules). */
    internal fun isSafeRelativePath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith('/') && '\\' !in path &&
            path.split('/').none { it == ".." || it == "." || it.isBlank() }

    /**
     * Persist a proposal + its skill bundle. `proposal.json` is written LAST: a crash
     * mid-write leaves a directory that [listPending] skips instead of a half-valid entry.
     */
    fun saveProposal(filesRoot: File, proposal: ForgeProposal, skillFiles: Map<String, String>): Boolean {
        if (!isSafeId(proposal.id)) return false
        if (skillFiles.isEmpty() || skillFiles.size > MAX_SKILL_FILES) return false
        var total = 0L
        for ((path, content) in skillFiles) {
            if (!isSafeRelativePath(path)) return false
            val bytes = content.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_SKILL_FILE_BYTES) return false
            total += bytes
        }
        if (total > MAX_SKILL_TOTAL_BYTES) return false
        return runCatching {
            val dir = proposalDir(filesRoot, proposal.id)
            val skillDir = File(dir, "skill")
            if (!skillDir.isDirectory && !skillDir.mkdirs()) error("cannot create staging dir")
            for ((path, content) in skillFiles) {
                val target = File(skillDir, path)
                target.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) error("cannot create ${it.path}") }
                target.writeText(content)
            }
            writeJsonAtomically(File(dir, "proposal.json"), json.encodeToString(ForgeProposal.serializer(), proposal))
            true
        }.getOrDefault(false)
    }

    /** Pending proposals, the one that saves the most first. */
    fun listPending(filesRoot: File): List<ForgeProposal> = listPendingUnsorted(filesRoot)
        .sortedWith(compareByDescending<ForgeProposal> { it.priority }.thenByDescending { it.createdAtMs })

    private fun listPendingUnsorted(filesRoot: File): List<ForgeProposal> {
        val entries = pendingDir(filesRoot).listFiles() ?: return emptyList()
        return entries.asSequence()
            .filter { it.isDirectory && isSafeId(it.name) }
            .mapNotNull { readProposal(File(it, "proposal.json")) }
            .filter { it.status == ForgeProposal.STATUS_PENDING }
            .sortedByDescending { it.createdAtMs }
            .toList()
    }

    /** The staged skill bundle (relative path -> content); empty when unreadable. */
    fun readSkillFiles(filesRoot: File, id: String): Map<String, String> {
        if (!isSafeId(id)) return emptyMap()
        val skillDir = stagingSkillDir(filesRoot, id)
        if (!skillDir.isDirectory) return emptyMap()
        return skillDir.walkTopDown()
            .filter { it.isFile }
            .associate { file ->
                file.relativeTo(skillDir).path.replace(File.separatorChar, '/') to file.readText()
            }
    }

    fun removePending(filesRoot: File, id: String): Boolean {
        if (!isSafeId(id)) return false
        return runCatching { proposalDir(filesRoot, id).deleteRecursively() }.getOrDefault(false)
    }

    /** Append a decided proposal to the bounded history (newest first). */
    fun recordHistory(filesRoot: File, proposal: ForgeProposal) {
        runCatching {
            val file = File(forgeDir(filesRoot), "history.json")
            val existing = readHistoryFile(file)
            val updated = (listOf(proposal) + existing).take(HISTORY_LIMIT)
            writeJsonAtomically(file, json.encodeToString(ListSerializer(ForgeProposal.serializer()), updated))
        }
    }

    fun history(filesRoot: File): List<ForgeProposal> =
        readHistoryFile(File(forgeDir(filesRoot), "history.json"))

    private fun readHistoryFile(file: File): List<ForgeProposal> {
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString(ListSerializer(ForgeProposal.serializer()), file.readText())
        }.getOrDefault(emptyList())
    }

    private fun readProposal(file: File): ForgeProposal? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(ForgeProposal.serializer(), file.readText()) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
    }

    private fun writeJsonAtomically(file: File, content: String) {
        file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) error("cannot move ${tmp.path} into place")
        }
    }
}

package me.rerere.rikkahub.data.forge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Forge round - approving/rejecting a staged proposal. Approval installs the skill bundle
 * into the live skills directory through the atomic multi-file writer, stamps a
 * `.forge-meta.json` provenance marker next to SKILL.md, records history, and drops the
 * staging copy. Rejection records history and drops the staging copy. Both are
 * deliberately synchronous file operations so the UI can report a truthful result.
 */
@Serializable
data class ForgeMeta(
    val generatedAtMs: Long,
    val approvedAtMs: Long,
    val modelId: String = "",
    val evidenceRunIds: List<String> = emptyList(),
    val rationale: String = "",
    val testPassed: Boolean? = null,
    val testNotes: String = "",
    /** Where the displaced bundle went when this approval replaced a skill. */
    val replacedBackupPath: String? = null,
    val version: Int = 1,
    val scorecard: Scorecard? = null,
)

object ForgeApplier {

    private val json = Json { prettyPrint = true; encodeDefaults = true }

    /** Approve-time outcomes; the collision case asks the caller first. */
    enum class ApproveOutcome { INSTALLED, INSTALLED_REPLACING, NEEDS_REPLACE_CONFIRMATION, FAILED }

    /**
     * Install the proposal's staged bundle. The collision check is re-run AT
     * APPROVE TIME (the draft-time check can be stale: a user-installed skill or a second
     * proposal can take the name meanwhile); a live skill under the same name yields
     * [ApproveOutcome.NEEDS_REPLACE_CONFIRMATION] until the caller passes
     * `replaceExisting = true`, and a replace first copies the displaced bundle to
     * `skills/.backup/<name>` so the install is reversible ([restoreBackup]).
     */
    fun approve(
        filesRoot: java.io.File,
        skillManager: me.rerere.rikkahub.data.files.SkillManager,
        proposal: ForgeProposal,
        decidedAtMs: Long,
        replaceExisting: Boolean = false,
    ): ApproveOutcome {
        val files = ForgeStore.readSkillFiles(filesRoot, proposal.id)
        if (files.isEmpty() || "SKILL.md" !in files) return ApproveOutcome.FAILED
        val existingDir = skillManager.getSkillDir(proposal.skillName)
        val collision = existingDir != null && existingDir.isDirectory
        // An improvement replaces its own skill by design; anything else asks first.
        val improving = proposal.kind == ForgeProposal.KIND_IMPROVE
        if (collision && !replaceExisting && !improving) return ApproveOutcome.NEEDS_REPLACE_CONFIRMATION
        // Phase 2 - the version being replaced is kept for a one-tap rollback.
        if (collision) ForgeVersions.snapshot(skillManager, proposal.skillName)
        val backupPath = if (collision && !improving) backupDisplacedSkill(skillManager, proposal.skillName) else null
        val meta = ForgeMeta(
            generatedAtMs = proposal.createdAtMs,
            approvedAtMs = decidedAtMs,
            modelId = proposal.modelId,
            evidenceRunIds = proposal.evidenceRunIds,
            rationale = proposal.rationale,
            testPassed = proposal.testPassed,
            testNotes = proposal.testNotes,
            replacedBackupPath = backupPath,
            version = proposal.version,
            scorecard = proposal.scorecard,
        )
        val installed = skillManager.saveSkillFilesAtomically(
            skillName = proposal.skillName,
            files = files + (FORGE_META_FILE to json.encodeToString(ForgeMeta.serializer(), meta)),
        )
        if (!installed) return ApproveOutcome.FAILED
        ForgeStore.recordHistory(filesRoot, proposal.copy(status = ForgeProposal.STATUS_APPROVED))
        ForgeStore.removePending(filesRoot, proposal.id)
        return if (collision) ApproveOutcome.INSTALLED_REPLACING else ApproveOutcome.INSTALLED
    }

    /**
     * Single-slot copy of the bundle an approval is about to displace, under
     * `skills/.backup/<name>`. Best-effort: a failed backup never blocks the install but is
     * logged (and the meta records no path, so the UI can not offer a phantom restore).
     */
    private fun backupDisplacedSkill(
        skillManager: me.rerere.rikkahub.data.files.SkillManager,
        skillName: String,
    ): String? = runCatching {
        val from = skillManager.getSkillDir(skillName) ?: return null
        val target = java.io.File(java.io.File(skillManager.getSkillsDir(), ".backup"), skillName)
        target.deleteRecursively()
        from.copyRecursively(target, overwrite = true)
        target.absolutePath
    }.onFailure {
        android.util.Log.w("ForgeApplier", "displaced-skill backup failed: ${it.message}", it)
    }.getOrNull()

    /** Put the displaced bundle back (the reverse of a replace-approval). */
    fun restoreBackup(
        skillManager: me.rerere.rikkahub.data.files.SkillManager,
        skillName: String,
    ): Boolean = runCatching {
        val backup = java.io.File(java.io.File(skillManager.getSkillsDir(), ".backup"), skillName)
        if (!backup.isDirectory) return false
        val files = backup.walkTopDown().filter { it.isFile }.associate {
            it.relativeTo(backup).path to it.readBytes()
        }
        files.isNotEmpty() && skillManager.saveSkillFileBytesAtomically(skillName, files)
    }.getOrDefault(false)

    fun reject(filesRoot: java.io.File, proposal: ForgeProposal, decidedAtMs: Long): Boolean {
        ForgeStore.recordHistory(
            filesRoot,
            proposal.copy(status = ForgeProposal.STATUS_REJECTED, testNotes = proposal.testNotes),
        )
        return ForgeStore.removePending(filesRoot, proposal.id)
    }

    const val FORGE_META_FILE = ".forge-meta.json"
}

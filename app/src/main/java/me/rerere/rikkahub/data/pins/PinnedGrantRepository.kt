package me.rerere.rikkahub.data.pins

import android.util.Log
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.canonicalJson
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.db.dao.PinnedGrantDao
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

private const val TAG = "PinnedGrants"

/** In noBackupFilesDir: an applied restore leaves it; [PinnedGrantRepository] wipes every pin on its next read. */
const val PINS_WIPE_MARKER = "pins-wipe-pending"

/** A pin's kind: one exact call, or a personal-data read the job may make. */
enum class PinKind(val value: String) {
    EXACT("exact"),
    READ("read"),
}

/**
 * Pinned approvals on his scheduled jobs (DOCS/threat-model.md, "Pinned approvals"). Only the
 * scheduled-job screens create pins, after a biometric or device-PIN prompt; no tool may.
 *
 * A pin is used only while its MAC ([PinMac]) and the job's content hash ([jobContentHash]) both
 * check out: [validPinsFor] deletes, and logs, every row that fails either.
 */
class PinnedGrantRepository(
    private val dao: PinnedGrantDao,
    private val mac: PinMac,
    /** [PINS_WIPE_MARKER], left by an applied restore: the next read wipes every pin first. */
    private val wipeMarker: File? = null,
) {
    /**
     * Pins [tool] on [job]: for [PinKind.EXACT], the call with exactly [argsJson]; for
     * [PinKind.READ], the tool with any arguments ([argsJson] null). Null when the call can't be
     * pinned or the Keystore can't sign. Pinning the same thing twice keeps the first pin.
     */
    suspend fun create(job: ScheduledJobEntity, kind: PinKind, tool: String, argsJson: String?): PinnedGrantEntity? {
        val args = when (kind) {
            PinKind.EXACT -> argsJson?.let { exactPinArgs(tool, it) } ?: return null
            PinKind.READ -> if (tool in ToolApprovalDefaults.PIN_READ_TOOLS && argsJson == null) null else return null
        }
        val hash = jobContentHash(job)
        validPinsFor(job).firstOrNull { it.kind == kind.value && it.tool == tool && it.argsCanonical == args }
            ?.let { return it }
        val signature = mac.sign(OWNER_JOB, job.id, kind.value, tool, args, hash) ?: return null
        val row = PinnedGrantEntity(
            id = Uuid.random().toString(),
            ownerKind = OWNER_JOB,
            ownerId = job.id,
            kind = kind.value,
            tool = tool,
            argsCanonical = args,
            contentHash = hash,
            createdAtMs = System.currentTimeMillis(),
            mac = signature,
        )
        dao.insert(row)
        return row
    }

    /** The job's pin rows as stored, unchecked: for display, [validPinsFor] for use. */
    suspend fun listForJob(jobId: String): List<PinnedGrantEntity> {
        wipeAfterRestore()
        return dao.forOwner(OWNER_JOB, jobId)
    }

    /** Every pin row, unchecked (Settings › Pinned approvals). */
    suspend fun all(): List<PinnedGrantEntity> {
        wipeAfterRestore()
        return dao.all()
    }

    /** After a restore, before any pin is read: every pin goes, then the marker. */
    private suspend fun wipeAfterRestore() {
        val marker = wipeMarker?.takeIf { it.exists() } ?: return
        val wiped = dao.deleteAll()
        Log.w(TAG, "restore applied: $wiped pin(s) wiped")
        if (!marker.delete()) Log.w(TAG, "pin wipe marker could not be deleted; the next read wipes again")
    }

    suspend fun revoke(id: String) {
        dao.delete(id)
    }

    suspend fun revokeAll() {
        dao.deleteAll()
    }

    /**
     * [job]'s pins that may act now. A row whose MAC fails (restored, planted or edited), whose
     * content hash is not the job's current one (the job was edited), or that names something no
     * longer pinnable is deleted and logged.
     */
    suspend fun validPinsFor(job: ScheduledJobEntity): List<PinnedGrantEntity> {
        wipeAfterRestore()
        val hash = jobContentHash(job)
        return dao.forOwner(OWNER_JOB, job.id).filter { row ->
            val signed = mac.check(row)
            if (signed == null) {
                // The Keystore can't sign right now: this run gets no pins, and none is lost.
                Log.w(TAG, "pin ${row.id} on job ${job.id} not checkable now; not used")
                return@filter false
            }
            val reason = when {
                !signed -> "bad MAC"
                row.contentHash != hash -> "job edited"
                !stillPinnable(row) -> "not pinnable"
                else -> null
            }
            if (reason != null) {
                Log.w(TAG, "pin ${row.id} on job ${job.id} dropped: $reason")
                dao.delete(row.id)
            }
            reason == null
        }
    }

    private fun stillPinnable(row: PinnedGrantEntity): Boolean = when (row.kind) {
        PinKind.EXACT.value -> row.argsCanonical?.let { exactPinArgs(row.tool, it) } == row.argsCanonical
        PinKind.READ.value -> row.tool in ToolApprovalDefaults.PIN_READ_TOOLS && row.argsCanonical == null
        else -> false
    }

    companion object {
        const val OWNER_JOB = "job"

        /**
         * [argsJson] in its canonical form when one exact call of [tool] may be pinned, else null.
         * A web_fetch pin is a GET with a URL and no body: a body is data going out. A
         * `{{key:NAME}}` placeholder stays as written; the value is filled in when the call runs.
         */
        fun exactPinArgs(tool: String, argsJson: String): String? {
            if (tool !in ToolApprovalDefaults.PIN_EXACT_TOOLS) return null
            val args = try {
                Json.parseToJsonElement(argsJson) as? JsonObject
            } catch (e: kotlinx.serialization.SerializationException) {
                Log.w(TAG, "unparseable arguments for a $tool pin", e)
                null
            } ?: return null
            if (tool == "web_fetch") {
                val method = (args["method"] as? JsonPrimitive)?.contentOrNull
                if (method != null && !method.equals("GET", ignoreCase = true)) return null
                if (args["body"].let { it != null && it !is JsonNull }) return null
                if ((args["url"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) return null
            }
            return canonicalJson(argsJson)
        }
    }
}

/**
 * SHA-256 over everything that changes what [job] does or when it runs: mode, prompt, the
 * canonical actions, ask policy, delivery, assistant, whether it is a daily brief (the "brief"
 * tag adds his day context to the prompt), every schedule field and the run caps. Name,
 * description, other tags, enabled and the counters are left out, so renaming or pausing a job
 * keeps its pins and any other edit voids them.
 */
fun jobContentHash(job: ScheduledJobEntity): String {
    val fields = listOf(
        "brief" to me.rerere.rikkahub.service.isDailyBriefJob(job).toString(),
        "mode" to job.mode,
        "prompt" to job.prompt,
        "actions" to job.actionsJson?.let(::canonicalJson),
        "ask_policy" to job.askPolicy,
        "deliver_to" to job.deliverTo,
        "assistant" to job.assistantId,
        "schedule_type" to job.scheduleType,
        "at" to job.atUnixMs?.toString(),
        "interval" to job.intervalSeconds?.toString(),
        "cron" to job.cronExpression,
        "timezone" to job.timezone,
        "start" to job.startAtUnixMs?.toString(),
        "end" to job.endAtUnixMs?.toString(),
        "catchup" to job.catchup,
        "max_runs" to job.maxRuns?.toString(),
        "max_runs_per_day" to job.maxRunsPerDay?.toString(),
    )
    val input = fields.joinToString("") { (name, value) -> "$name=" + (if (value == null) "-1:" else "${value.length}:$value") }
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

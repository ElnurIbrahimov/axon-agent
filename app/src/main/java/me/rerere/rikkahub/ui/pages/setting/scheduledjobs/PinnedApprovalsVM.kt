package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.util.Log
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.pins.PinKind
import me.rerere.rikkahub.data.pins.PinnedGrantRepository
import me.rerere.rikkahub.data.pins.jobContentHash
import me.rerere.rikkahub.data.repository.ScheduledJobRepository

private const val TAG = "PinnedApprovalsVM"

/** One exact call he may pin: [argsJson] is its canonical form, shown whole. */
data class PinCandidate(val tool: String, val argsJson: String)

/**
 * The reads a job may be pinned to make, as he sees them. Each group pins every tool in it.
 * [more]: shown under "More" (contacts and call log).
 */
enum class PinReadGroup(val tools: List<String>, val more: Boolean) {
    NOTIFICATIONS(listOf("list_recent_notifications", "list_active_notifications"), more = false),
    SMS(listOf("list_sms_inbox", "search_sms"), more = false),
    EMAIL(listOf("email_list_unread", "email_search", "email_read"), more = false),
    CONTACTS(listOf("list_contacts", "search_contacts"), more = true),
    CALL_LOG(listOf("list_call_log"), more = true),
}

/**
 * What the job's "Allowed while you're away" section shows. [shownHash] is the job's content
 * hash as shown: a pin is made only if the job is still that job after his fingerprint.
 */
data class JobPinsState(
    val pins: List<PinnedGrantEntity> = emptyList(),
    val candidates: List<PinCandidate> = emptyList(),
    val shownHash: String? = null,
)

/**
 * A web_fetch candidate aimed at one of his own servers (My servers, or a private address): a job
 * runs unattended, where only public addresses are reachable (blocked_address), so a pin of it
 * could never run. The pin sheet offers no Pin for it and says why.
 */
internal fun pinNeedsHisNetwork(candidate: PinCandidate, myServers: List<String>): Boolean {
    if (candidate.tool != "web_fetch") return false
    val args = try {
        Json.parseToJsonElement(candidate.argsJson) as? JsonObject
    } catch (bad: SerializationException) {
        Log.w("PinnedApprovals", "pin candidate args unreadable", bad)
        null
    } ?: return false
    val url = (args["url"] as? JsonPrimitive)?.contentOrNull ?: return false
    val host = try {
        java.net.URI(url.trim()).host
    } catch (bad: java.net.URISyntaxException) {
        Log.w("PinnedApprovals", "pin candidate url unreadable", bad)
        null
    }?.lowercase()?.trimEnd('.') ?: return false
    return host == "localhost" || host.endsWith(".localhost") ||
        me.rerere.rikkahub.data.ai.net.MyServers.matches(me.rerere.rikkahub.data.ai.net.MyServers.entries(myServers), host) ||
        me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral(host.removePrefix("[").removeSuffix("]"))
}

/** How a pin request ended. */
enum class PinOutcome {
    PINNED,
    /** Not confirmed as him, or the phone could not sign it. */
    NOT_PINNED,
    /** The job changed since he saw it (an edit from another chat): review it again. */
    JOB_CHANGED,
}

/**
 * A row on Settings › Pinned approvals, with its job's name (null when the job is gone): one exact
 * pin, or every read pin of one group (SMS, Email, …) on one job. A group is shown and revoked as
 * one row, so revoking "Read: Email" leaves none of its reads behind.
 */
data class PinListItem(val pins: List<PinnedGrantEntity>, val jobName: String?) {
    val pin: PinnedGrantEntity get() = pins.first()
}

/** True when any read of this group is pinned: a partly pinned group still reads while he's away, so it shows Revoke. */
internal fun PinReadGroup.isPinnedIn(pins: List<PinnedGrantEntity>): Boolean =
    pins.any { it.kind == PinKind.READ.value && it.tool in tools }

private fun readGroupOf(pin: PinnedGrantEntity): PinReadGroup? =
    if (pin.kind == PinKind.READ.value) PinReadGroup.entries.firstOrNull { pin.tool in it.tools } else null

/**
 * Pinned approvals on his scheduled jobs. The only place pins are made: every create first asks
 * [pinExact] / [pinReads]'s `authenticate` (the fingerprint or the phone's PIN) and pins nothing
 * when he is not confirmed. A pin candidate is only something he approved once: an approved
 * parked call of this job, or a literal action of a direct job.
 */
class PinnedApprovalsVM(
    private val pinRepository: PinnedGrantRepository,
    private val jobs: ScheduledJobRepository,
    private val approvals: CronApprovalDao,
) : ViewModel() {

    /** The job's valid pins and what it could still pin. */
    suspend fun loadJob(jobId: String): JobPinsState = withContext(Dispatchers.IO) {
        val job = jobs.getById(jobId) ?: return@withContext JobPinsState()
        val pins = pinRepository.validPinsFor(job)
        val pinned = pins.filter { it.kind == PinKind.EXACT.value }.map { PinCandidate(it.tool, it.argsCanonical.orEmpty()) }.toSet()
        val approved = approvals.approvedForJob(jobId).mapNotNull { candidateOf(it.toolName, it.argsJson) }
        val literal = if (job.mode == "direct") directActions(job.actionsJson) else emptyList()
        JobPinsState(
            pins = pins,
            candidates = (approved + literal).distinct().filter { it !in pinned },
            shownHash = jobContentHash(job),
        )
    }

    /**
     * Pins [candidate] on [jobId] once [authenticate] confirms it is him, and only if the job is
     * still the one he saw ([shownHash]).
     */
    suspend fun pinExact(
        jobId: String,
        candidate: PinCandidate,
        shownHash: String?,
        authenticate: suspend () -> Boolean,
    ): PinOutcome = pinAfterProof(jobId, shownHash, authenticate) { job ->
        pinRepository.create(job, PinKind.EXACT, candidate.tool, candidate.argsJson) != null
    }

    /** Pins every read in [tools] on [jobId], the same way as [pinExact]. */
    suspend fun pinReads(
        jobId: String,
        tools: List<String>,
        shownHash: String?,
        authenticate: suspend () -> Boolean,
    ): PinOutcome = pinAfterProof(jobId, shownHash, authenticate) { job ->
        tools.map { tool -> pinRepository.create(job, PinKind.READ, tool, null) != null }.all { it }
    }

    private suspend fun pinAfterProof(
        jobId: String,
        shownHash: String?,
        authenticate: suspend () -> Boolean,
        pin: suspend (ScheduledJobEntity) -> Boolean,
    ): PinOutcome {
        if (shownHash == null || !authenticate()) return PinOutcome.NOT_PINNED
        return withContext(Dispatchers.IO) {
            // Re-read after the prompt: an edit landing meanwhile is not what he confirmed.
            val job = jobs.getById(jobId) ?: return@withContext PinOutcome.JOB_CHANGED
            when {
                jobContentHash(job) != shownHash -> PinOutcome.JOB_CHANGED
                pin(job) -> PinOutcome.PINNED
                else -> PinOutcome.NOT_PINNED
            }
        }
    }

    suspend fun revoke(pinId: String) = withContext(Dispatchers.IO) { pinRepository.revoke(pinId) }

    /** Every pin across all jobs that still checks out, with its job's name. */
    suspend fun loadAll(): List<PinListItem> = withContext(Dispatchers.IO) {
        pinRepository.all().map { it.ownerId }.distinct().flatMap { jobId ->
            val job = jobs.getById(jobId)
            if (job == null) {
                // A pin whose job is gone acts on nothing: drop it.
                pinRepository.listForJob(jobId).forEach { pinRepository.revoke(it.id) }
                emptyList()
            } else {
                pinRepository.validPinsFor(job)
                    .groupBy { pin -> readGroupOf(pin)?.let { "read:${it.name}" } ?: pin.id }
                    .values.map { PinListItem(it, job.name) }
            }
        }
    }

    /** Revokes every pin of a Pinned approvals row: the exact pin, or the whole read group. */
    suspend fun revokeRow(item: PinListItem) = withContext(Dispatchers.IO) {
        item.pins.forEach { pinRepository.revoke(it.id) }
    }

    suspend fun revokeAll() = withContext(Dispatchers.IO) { pinRepository.revokeAll() }

    private fun candidateOf(tool: String, argsJson: String): PinCandidate? =
        PinnedGrantRepository.exactPinArgs(tool, argsJson)?.let { PinCandidate(tool, it) }

    private fun directActions(actionsJson: String?): List<PinCandidate> {
        val actions = try {
            actionsJson?.let { Json.parseToJsonElement(it) as? JsonArray }
        } catch (e: SerializationException) {
            Log.w(TAG, "direct actions unreadable", e)
            null
        } ?: return emptyList()
        return actions.mapNotNull { action ->
            val obj = action as? JsonObject ?: return@mapNotNull null
            val tool = (obj["tool"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val args = obj["args"] as? JsonObject ?: return@mapNotNull null
            candidateOf(tool, args.toString())
        }
    }
}

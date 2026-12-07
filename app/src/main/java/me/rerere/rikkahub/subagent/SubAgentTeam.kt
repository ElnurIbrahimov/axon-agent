package me.rerere.rikkahub.subagent

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MAX_TOOL_OUTPUT_BYTES
import me.rerere.rikkahub.data.ai.tools.OutwardActions
import me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME
import me.rerere.rikkahub.data.ai.truncateToolOutputInBand

/**
 * What a run can show for its claims: the tools it actually ran (successfully), how many web
 * searches and how many page reads. Cheap evidence the lead reads next to the result, so a member
 * that cites sources it never opened is visible ("no sources read").
 */
data class SubAgentEvidence(
    val toolsUsed: List<String> = emptyList(),
    val searches: Int = 0,
    val sourcesRead: Int = 0,
) {
    /** It names sources (links, "according to", a sources list) but read no page itself. */
    fun citesUnread(result: String?): Boolean = sourcesRead == 0 && claimsSources(result)

    companion object {
        val EMPTY = SubAgentEvidence()

        /** Reads of a web page (GET): what "sources read" counts. The web-read tools, as OutwardActions defines them. */
        internal val PAGE_READS: Set<String> = OutwardActions.WEB_GETS

        private val SOURCE_CUES = listOf("http://", "https://", "www.", "according to", "source:", "sources:")

        fun of(messages: List<UIMessage>): SubAgentEvidence {
            val used = LinkedHashSet<String>()
            var searches = 0
            var reads = 0
            for (message in messages) {
                for (call in message.getTools()) {
                    if (!call.isExecuted || call.toolName == UPDATE_PLAN_TOOL_NAME || isErrorOutput(call)) continue
                    used += call.toolName
                    if (isSearch(call.toolName)) searches++
                    if (call.toolName in PAGE_READS) reads++
                }
            }
            return SubAgentEvidence(used.toList(), searches, reads)
        }

        fun claimsSources(result: String?): Boolean {
            val text = result?.lowercase() ?: return false
            return SOURCE_CUES.any { it in text }
        }

        private fun isSearch(toolName: String): Boolean =
            toolName == "search_web" || toolName.contains("web_search")

        /** A call that answered with an error envelope did not search or read anything. */
        private fun isErrorOutput(call: UIMessagePart.Tool): Boolean {
            val first = call.output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text?.trimStart() ?: return false
            return first.startsWith("{\"error\"")
        }
    }
}

/**
 * Exactly one caller of [arrive] gets true: the last member to finish, or (with [firstWins]) the
 * first one that succeeded, else the last. Two members finishing at the same moment can neither
 * both think they are last (a double post) nor both think they are not (a lost post).
 */
class TeamJoinLatch(private val size: Int, private val firstWins: Boolean = false) {
    private val arrived = AtomicInteger(0)
    private val fired = AtomicBoolean(false)

    fun arrive(succeeded: Boolean): Boolean {
        val count = arrived.incrementAndGet()
        val due = count >= size || (firstWins && succeeded)
        return due && fired.compareAndSet(false, true)
    }

    val hasFired: Boolean get() = fired.get()
}

/** Pure pieces of a team dispatch: the plan of its members, their caps, the join and the slots. */
internal object SubAgentTeam {

    const val MAX_MEMBERS = 6

    /** A member's result in the joined envelope: at most this, or its share of [TEAM_RESULT_BYTES]. */
    const val MEMBER_RESULT_MAX_BYTES = 6 * 1024
    const val TEAM_RESULT_BYTES = 28 * 1024

    const val NOTE = "full text: subagent_get(id)"

    data class TaskSpec(val agent: String?, val task: String, val label: String?)

    /**
     * `tasks` to specs, in order. Null = not a usable list: not an array, an entry that is not an
     * object, or an entry with no task. Size limits are the caller's.
     */
    fun parseTasks(element: JsonElement?): List<TaskSpec>? {
        val array = element as? JsonArray ?: return null
        return array.map { entry ->
            val obj = entry as? JsonObject ?: return null
            val task = text(obj["task"]) ?: return null
            TaskSpec(agent = text(obj["agent"]), task = task, label = text(obj["label"]))
        }
    }

    private fun text(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** One member's share of the joined result: `min(6 KB, 28 KB / N)`. */
    fun memberResultBytes(members: Int): Int =
        minOf(MEMBER_RESULT_MAX_BYTES, TEAM_RESULT_BYTES / members.coerceAtLeast(1))

    /** One part's share of a background join message: the N parts split one tool-output budget. */
    fun joinPartBytes(parts: Int): Int = MAX_TOOL_OUTPUT_BYTES / parts.coerceAtLeast(1)

    /** Caps one join part's result to its share, with the in-band marker. */
    fun withResultShare(part: UIMessagePart.SubAgentResult, maxBytes: Int): UIMessagePart.SubAgentResult =
        part.result?.let { part.copy(result = truncateToolOutputInBand(it, maxBytes)) } ?: part

    /**
     * done | partial | failed | running. With wait "any", one success is the answer: the others
     * were stopped on purpose.
     */
    fun teamStatus(statuses: List<SubAgentStatus>, waitAny: Boolean): String {
        val succeeded = statuses.count { it == SubAgentStatus.SUCCEEDED }
        return when {
            statuses.any { it == SubAgentStatus.PENDING || it == SubAgentStatus.RUNNING } && !(waitAny && succeeded > 0) -> "running"
            succeeded == statuses.size || (waitAny && succeeded > 0) -> "done"
            succeeded == 0 -> "failed"
            else -> "partial"
        }
    }

    fun seconds(run: SubAgentRun, nowMs: Long): Long =
        (((run.finishedAtMs ?: nowMs) - run.startedAtMs) / 1000L).coerceAtLeast(0L)

    private fun resultOf(run: SubAgentRun): String? = run.result?.takeIf { it.isNotBlank() && !run.noResult }

    /**
     * The one joined result of a team call (the contract the in-chat team card reads):
     * `{"team","status","members":[{"id","agent","label","status","result","error","steps",
     * "tools_used","searches","sources_read","tokens","seconds","child_conversation_id"}],"note"}`.
     * A member whose result cites sources it never read also carries `"no_sources_read": true`.
     */
    fun envelope(
        teamId: String,
        runs: List<SubAgentRun>,
        evidence: Map<String, SubAgentEvidence>,
        agentNames: Map<String, String>,
        waitAny: Boolean,
        nowMs: Long,
    ): JsonObject = buildJsonObject {
        put("team", teamId)
        put("status", teamStatus(runs.map { it.status }, waitAny))
        val cap = memberResultBytes(runs.size)
        putJsonArray("members") {
            runs.forEach { run ->
                val proof = evidence[run.id] ?: SubAgentEvidence.EMPTY
                val result = resultOf(run)
                addJsonObject {
                    put("id", run.id)
                    put("agent", agentNames[run.id])
                    put("label", run.label)
                    put("status", run.status.name)
                    put("result", result?.let { truncateToolOutputInBand(it, cap) })
                    put("error", run.error?.takeIf { it.isNotBlank() })
                    put("steps", run.tripCount)
                    putJsonArray("tools_used") { proof.toolsUsed.forEach { add(it) } }
                    put("searches", proof.searches)
                    put("sources_read", proof.sourcesRead)
                    put("tokens", run.tokensIn + run.tokensOut)
                    put("seconds", seconds(run, nowMs))
                    put("child_conversation_id", run.childConversationId)
                    if (proof.citesUnread(result)) put("no_sources_read", true)
                }
            }
        }
        put("note", NOTE)
    }

    /** A completion part's metadata: the team, the agent and its evidence (the model sees a line of it). */
    fun partMetadata(
        run: SubAgentRun,
        evidence: SubAgentEvidence,
        agentName: String?,
        nowMs: Long,
    ): JsonObject = buildJsonObject {
        run.teamId?.let { put("team", it) }
        agentName?.let { put("agent", it) }
        run.childConversationId?.let { put("child_conversation_id", it) }
        put("steps", run.tripCount)
        putJsonArray("tools_used") { evidence.toolsUsed.forEach { add(it) } }
        put("searches", evidence.searches)
        put("sources_read", evidence.sourcesRead)
        put("tokens", run.tokensIn + run.tokensOut)
        put("seconds", seconds(run, nowMs))
        if (evidence.citesUnread(resultOf(run))) put("no_sources_read", true)
    }

    /** The N parts of a background team's single join message, in member order. */
    fun joinParts(
        runs: List<SubAgentRun>,
        evidence: Map<String, SubAgentEvidence>,
        agentNames: Map<String, String>,
        nowMs: Long,
    ): List<UIMessagePart.SubAgentResult> = runs.map { run ->
        UIMessagePart.SubAgentResult(
            runId = run.id,
            label = run.label,
            status = run.status.name,
            result = resultOf(run),
            error = run.error?.takeIf { it.isNotBlank() },
            requester = run.parentAssistantId.takeIf { it.isNotBlank() },
            metadata = partMetadata(run, evidence[run.id] ?: SubAgentEvidence.EMPTY, agentNames[run.id], nowMs),
        )
    }

    /** The ledger row of one run: enough to find its chat, its agent and its team after a restart. */
    fun ledgerMetadata(run: SubAgentRun): JsonObject = buildJsonObject {
        put("label", run.label)
        put("parent_assistant_id", run.parentAssistantId)
        put("run_in_background", run.runInBackground)
        run.agentId?.let { put("agent_id", it) }
        run.teamId?.let { put("team_id", it) }
        run.parentToolCallId?.let { put("parent_tool_call_id", it) }
        run.childConversationId?.let { put("child_conversation_id", it) }
    }

    /** Merged into the row once the child chat exists. */
    fun childMetadata(childConversationId: String): JsonObject = buildJsonObject {
        put("child_conversation_id", childConversationId)
    }

    // ---- Slots ----

    private val LOCAL_HOSTS = listOf("localhost", "127.0.0.1", "192.168.", "10.0.", "10.10.")

    /** Which provider a run calls: "local:" + id for a model on this phone or the home network. */
    fun providerSlotKey(provider: ProviderSetting?): String? {
        provider ?: return null
        val address = (provider as? ProviderSetting.OpenAI)?.baseUrl.orEmpty()
        val local = provider.javaClass.simpleName.contains("Local", ignoreCase = true) ||
            LOCAL_HOSTS.any { address.contains(it) }
        return (if (local) "local:" else "") + provider.id
    }

    /** A local model works on one run at a time; a remote provider is bounded by the caps only. */
    fun providerSlots(key: String): Int? = if (key.startsWith("local:")) 1 else null

    data class ActiveSlot(val assistantId: String, val providerKey: String?)

    sealed class Admission {
        data object Admit : Admission()
        data class Wait(val reason: String) : Admission()
    }

    /** May one more run of [assistantId] on [providerKey] start, given the runs already working? */
    fun admission(
        active: List<ActiveSlot>,
        assistantId: String,
        providerKey: String?,
        perAssistantCap: Int,
        globalCap: Int = SubAgentDefaults.GLOBAL_CONCURRENCY_CAP,
    ): Admission {
        if (active.size >= globalCap) return Admission.Wait("global_cap_reached")
        if (active.count { it.assistantId == assistantId } >= perAssistantCap) return Admission.Wait("assistant_cap_reached")
        val slots = providerKey?.let { providerSlots(it) }
        if (slots != null && active.count { it.providerKey == providerKey } >= slots) return Admission.Wait("provider_busy")
        return Admission.Admit
    }
}

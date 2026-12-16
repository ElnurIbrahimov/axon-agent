package me.rerere.rikkahub.subagent

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.model.Assistant

/** The tool a roster puts in reach; also the name owner consent is checked for. */
internal const val SUBAGENT_DISPATCH_TOOL = "subagent_dispatch"

/**
 * Who an assistant can hand work to: its own seats (B7: the shared library became seats on every
 * lead with Sub-agents on, so there is no second list). A disabled or nameless seat is invisible.
 * Two seats with the same name stay a loud error at resolution ([SubAgentProfileResolver]): a run
 * never lands on whichever came first.
 */
internal object SubAgentRoster {

    fun merged(roster: List<SubAgentProfile>): List<SubAgentProfile> =
        roster.filter { it.enabled && key(it.name) != null }

    fun resolve(agentName: String?, roster: List<SubAgentProfile>): SubAgentProfileResolver.Result =
        SubAgentProfileResolver.resolve(agentName, merged(roster))

    fun hasEnabled(roster: List<SubAgentProfile>): Boolean = roster.any { it.enabled && key(it.name) != null }

    /**
     * The tools a roster puts in the always-visible set: the dispatch tool, for an assistant with
     * an enabled roster of its own, so the lead can delegate without a tool_search first; and the
     * crew-task board tools ([me.rerere.rikkahub.room.CREW_TASK_TOOL_NAMES]), which exist in a
     * one-to-one chat only while its crew task runs, so the lead can plan and report without one
     * either. Fixed per assistant, so it never flips between steps (the cached prefix holds).
     */
    fun coreFor(assistant: Assistant): Set<String> =
        if (hasEnabled(assistant.subAgents)) setOf(SUBAGENT_DISPATCH_TOOL) + me.rerere.rikkahub.room.CREW_TASK_TOOL_NAMES else emptySet()

    private fun key(name: String): String? = name.trim().lowercase().takeIf { it.isNotEmpty() }
}

/**
 * A lead's seats as a crew sees them (B7): who may work, the roster of a crew task in a one-to-one
 * chat, and "only when I name it".
 */
internal object CrewSeats {

    /** The lead's seats that can work: enabled, named, and linked to a crew member that exists. */
    fun working(lead: Assistant, assistants: List<Assistant>): List<SubAgentProfile> {
        val ids = assistants.mapTo(HashSet()) { it.id }
        return lead.subAgents.filter { seat ->
            val member = seat.linkedAssistantId
            seat.enabled && seat.name.isNotBlank() && member != null && member != lead.id && member in ids
        }
    }

    /** A crew task's roster in a one-to-one chat: the lead, then its working seats' crew members (once each). */
    fun roster(lead: Assistant, assistants: List<Assistant>): List<Uuid> =
        (listOf(lead.id) + working(lead, assistants).mapNotNull { it.linkedAssistantId }).distinct()

    /**
     * Why [seat] may not take this work, or null: a seat he set to "only when I name it" works only
     * when [ownerText], his last message, names it (with or without `@`), or when he started a crew
     * task ([ownerConsent]: "Crew task:" is his consent for the crew to work). Null for an
     * auto-delegate seat or an ad-hoc run.
     */
    fun onlyWhenNamedRefusal(seat: SubAgentProfile?, ownerText: String?, ownerConsent: Boolean = false): String? {
        if (seat == null || seat.autoDelegate || ownerConsent) return null
        if (ownerText != null && me.rerere.rikkahub.room.RoomMention.namesLoosely(ownerText, seat.name)) return null
        return "${seat.name.trim()} works only when the owner names it"
    }
}

/**
 * One run as fixed at dispatch: the roster entry as it was then (an edit mid-run changes nothing)
 * and what its child chat gets.
 */
data class SubAgentChildPlan(
    val profile: SubAgentProfile?,
    /** The assistant the child chat runs as: the linked one, else the lead. */
    val childAssistantId: Uuid,
    val linkedAssistantId: Uuid?,
    /** The child's SYSTEM prompt: the agent's instructions plus its lessons. Stable per agent. */
    val systemPrompt: String,
    /** Null = the child assistant's own model. */
    val chatModelId: Uuid?,
    /** Persisted on the child chat. False = no memory; null = the child assistant's own setting. */
    val memoryEnabled: Boolean?,
    /** Exact tool scope; null = the safe narrow default. */
    val tools: List<String>?,
    /** His per-agent grant to read web pages (GET), already dropped where it may not apply. */
    val readsWeb: Boolean,
    val maxTrips: Int,
    val timeoutSeconds: Int,
    val maxTokensPerRun: Int?,
) {
    val agentId: String? get() = profile?.id?.toString()
    val agentName: String? get() = profile?.name?.trim()?.takeIf { it.isNotEmpty() }
}

/** Pure: (roster entry, lead, request) to what the child chat gets. */
object SubAgentOverlay {

    const val MEMORY_NONE = "none"
    const val MEMORY_SHARED = "shared"
    const val MEMORY_OWN = "own"

    /** Lessons from his corrections that ride an agent's instructions, newest kept. */
    const val MAX_LESSONS = 10

    sealed class Result {
        data class Ok(val plan: SubAgentChildPlan) : Result()
        data class Failed(val error: String, val message: String) : Result()
    }

    /**
     * Resolves [request]'s agent against [parent]'s roster, then fixes the persona, model, memory,
     * tools and limits. A request `model_id` still wins over the
     * agent's model. An ad-hoc run (no agent) takes the lead's sub-agent defaults
     * (`subAgentModelId` / `subAgentSystemPrompt`). Unknown names, a missing linked assistant and
     * a missing model fail loudly; nothing silently falls back.
     */
    fun plan(
        request: SubAgentRequest,
        parent: Assistant,
        assistants: List<Assistant>,
        providers: List<ProviderSetting>,
    ): Result {
        val profile = when (val resolved = SubAgentRoster.resolve(request.agentName, parent.subAgents)) {
            is SubAgentProfileResolver.Result.NotRequested -> null
            is SubAgentProfileResolver.Result.Resolved -> resolved.profile
            is SubAgentProfileResolver.Result.Failed -> return Result.Failed("invalid_agent", resolved.message)
        }
        val linkedId = profile?.linkedAssistantId
        val linked = if (profile != null && linkedId != null) {
            assistants.firstOrNull { it.id == linkedId } ?: return Result.Failed(
                "invalid_agent",
                "agent \"${profile.name}\" runs as an assistant that no longer exists; link it again or remove the link",
            )
        } else {
            null
        }
        val memory = memoryMode(profile?.memory)
        // A linked agent runs AS that assistant, except when it shares the lead's memory: then it
        // runs as the lead (the lead's memory scope) with the linked one's instructions and model.
        val childAssistant = if (linked != null && memory != MEMORY_SHARED) linked else parent
        val modelResolution = resolveSubAgentModel(SubAgentModelResolver.resolve(request.modelId, providers), profile)
        val chatModelId = when (modelResolution) {
            is SubAgentModelResolver.Result.Resolved -> modelResolution.modelId
            is SubAgentModelResolver.Result.Failed -> return Result.Failed("invalid_model", modelResolution.message)
            is SubAgentModelResolver.Result.Inherit -> when {
                linked != null && childAssistant.id != linked.id -> linked.chatModelId
                profile != null -> null
                else -> when (val fallback = SubAgentModelResolver.resolve(parent.subAgentModelId?.toString(), providers)) {
                    is SubAgentModelResolver.Result.Resolved -> fallback.modelId
                    is SubAgentModelResolver.Result.Inherit -> null
                    is SubAgentModelResolver.Result.Failed -> return Result.Failed(
                        "invalid_model",
                        "this assistant's sub-agent model is not available. ${fallback.message}",
                    )
                }
            }
        }
        val memoryEnabled: Boolean? = when (memory) {
            MEMORY_SHARED -> null
            MEMORY_OWN -> if (linked != null) null else false
            else -> false
        }
        val tools = effectiveTools(profile?.tools, request.tools)
        val webOk = webAllowed(memoryEnabled, tools)
        val readsWeb = profile?.readsWeb == true && webOk
        val scopeTools = if (readsWeb && tools != null) (tools + HeadlessConversations.SUBAGENT_INHERITABLE).distinct() else tools
        return Result.Ok(
            SubAgentChildPlan(
                profile = profile,
                childAssistantId = childAssistant.id,
                linkedAssistantId = linked?.id,
                systemPrompt = persona(profile, linked, parent),
                chatModelId = chatModelId,
                memoryEnabled = memoryEnabled,
                tools = scopeTools,
                readsWeb = readsWeb,
                maxTrips = limit(request.maxTrips, SubAgentDefaults.DEFAULT_MAX_TRIPS, profile?.maxTrips, SubAgentDefaults.MAX_MAX_TRIPS),
                timeoutSeconds = limit(
                    request.timeoutSeconds,
                    SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
                    profile?.timeoutSeconds,
                    SubAgentDefaults.MAX_TIMEOUT_SECONDS,
                ),
                maxTokensPerRun = profile?.maxTokensPerRun?.takeIf { it > 0 },
            ),
        )
    }

    /** The request as it will run: the plan's limits and scope, and the agent it resolved to. */
    fun withPlan(request: SubAgentRequest, plan: SubAgentChildPlan): SubAgentRequest = request.copy(
        maxTrips = plan.maxTrips,
        timeoutSeconds = plan.timeoutSeconds,
        tools = plan.tools,
        agentId = plan.agentId,
        label = request.label?.takeIf { it.isNotBlank() } ?: plan.agentName?.take(SubAgentDefaults.MAX_LABEL_LENGTH),
    )

    /** "none" | "shared" | "own"; anything else reads as "none". */
    fun memoryMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        MEMORY_SHARED -> MEMORY_SHARED
        MEMORY_OWN -> MEMORY_OWN
        else -> MEMORY_NONE
    }

    /**
     * The child's system prompt: a linked assistant's own instructions, else the agent's, else
     * (ad-hoc) the lead's sub-agent prompt, else the built-in focused prompt; then his lessons.
     */
    fun persona(profile: SubAgentProfile?, linked: Assistant?, parent: Assistant): String {
        val base = when {
            linked != null -> linked.systemPrompt
            profile != null -> profile.systemPrompt
            else -> parent.subAgentSystemPrompt
        }.trim().ifEmpty { SubAgentDefaults.DEFAULT_SYSTEM_PROMPT }
        val lessons = profile?.lessons.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(MAX_LESSONS)
        if (lessons.isEmpty()) return base
        return base + "\n\n## Lessons from the owner\n" + lessons.joinToString("\n") { "- $it" }
    }

    /** The owner's list for this agent is the ceiling; the request may only narrow it. */
    fun effectiveTools(profileTools: List<String>?, requestTools: List<String>?): List<String>? = when {
        profileTools == null -> requestTools
        requestTools == null -> profileTools
        else -> requestTools.filter { it in profileTools }
    }

    /**
     * A limit the agent sets is the ceiling: a request left at the default takes the agent's value,
     * an explicit lower one stays. Always within 1..[max].
     */
    fun limit(requested: Int, default: Int, profileCap: Int?, max: Int): Int {
        val cap = profileCap?.takeIf { it > 0 } ?: return requested.coerceIn(1, max)
        return (if (requested == default) cap else minOf(requested, cap)).coerceIn(1, max)
    }

    /**
     * Web reads never sit beside the owner's private data: a child with memory in its prompt, or
     * with a private-read tool in its scope, gets no web grant at all (read, then fetch a URL
     * carrying it, all unasked).
     */
    fun webAllowed(memoryEnabled: Boolean?, tools: List<String>?): Boolean =
        memoryEnabled == false && tools.orEmpty().none { it in SubAgentToolScopes.PRIVATE_READS }

    /**
     * The GET web tools the child may run unattended: all of them under the agent's own grant,
     * else those the dispatching chat runs without asking ([inheritedFromParent]); none where
     * [webAllowed] says no.
     */
    fun webGrant(plan: SubAgentChildPlan, inheritedFromParent: Set<String>): Set<String> = when {
        !webAllowed(plan.memoryEnabled, plan.tools) -> emptySet()
        plan.readsWeb -> HeadlessConversations.SUBAGENT_INHERITABLE
        else -> inheritedFromParent
    }

    /**
     * The lead's assistant as a registered child chat runs it: the persisted persona is honoured
     * (even where the assistant does not allow per-chat prompts), and recent chats stay out.
     */
    fun forChildRun(assistant: Assistant, isChild: Boolean): Assistant =
        if (!isChild) {
            assistant
        } else {
            assistant.copy(allowConversationSystemPrompt = true, enableRecentChatsReference = false)
        }
}

/**
 * The child chats of runs working right now, by conversation id: what the chat service and the
 * loop need to treat them as such (persona, per-run token cap). In memory, like the tool scopes:
 * a process death loses them together, and a child is never resumed without [SubAgentChildGate].
 */
internal object SubAgentChildren {

    /**
     * [shellFrom]: the chat whose grants this helper's Termux shell may use ([HelperShell], RT-T);
     * null = no shell.
     */
    data class Entry(val runId: String, val systemPrompt: String, val maxTokensPerRun: Int?, val shellFrom: Uuid? = null)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun register(conversationId: Uuid, entry: Entry) {
        entries[conversationId.toString()] = entry
        SubAgentBudget.live.start(conversationId.toString())
    }

    fun remove(conversationId: Uuid) {
        entries.remove(conversationId.toString())
        SubAgentBudget.live.finish(conversationId.toString())
    }

    fun isChild(conversationId: Uuid): Boolean = entries.containsKey(conversationId.toString())

    fun entry(conversationId: Uuid): Entry? = entries[conversationId.toString()]

    fun tokensOf(conversationId: Uuid): Long = SubAgentBudget.live.tokensOf(conversationId.toString())

    /**
     * Called by the loop at every step of a child's turn with its spend so far: tokens, and money
     * on a model paid per token ([SubAgentBudget.paidUsd]). Non-null = stop now, and why
     * ([SubAgentBudget.capStop]). Null for any chat that is not a working child.
     */
    fun stepStop(conversationId: Uuid, tokensSoFar: () -> Long, usdSoFar: () -> Double): String? {
        val entry = entries[conversationId.toString()] ?: return null
        val used = tokensSoFar()
        val today = SubAgentBudget.live.report(conversationId.toString(), used, usdSoFar())
        return SubAgentBudget.capStop(entry.maxTokensPerRun, used, today.tokens, dailyUsd = today.usd)
    }
}

/**
 * Everything a child chat needs in memory before anything is sent into it: headless with no
 * approval channel, only the tools it may run unattended, its tool scope, its step cap, its web
 * grant and its persona. These live in memory while the headless mark persists, so any path that
 * sends into an existing child (a resume after process death) must go through [resume], which
 * re-applies them all and refuses to send otherwise. Without that the child would run with the
 * full tool surface and auto-approve.
 */
internal object SubAgentChildGate {

    /** [shellFrom]: the dispatching chat when its grants may cover this helper's shell commands ([HelperShell]). */
    data class Scope(val runId: String, val plan: SubAgentChildPlan, val webTools: Set<String>, val shellFrom: Uuid? = null)

    fun arm(conversationId: Uuid, scope: Scope) {
        HeadlessConversations.mark(conversationId)
        HeadlessConversations.markUnattendedOnly(conversationId)
        HeadlessConversations.inheritTools(conversationId, scope.webTools)
        ToolRuntimeLimits.setConversationMaxToolSteps(conversationId.toString(), scope.plan.maxTrips)
        scope.plan.tools
            ?.let { SubAgentToolScopes.set(conversationId, it) }
            ?: SubAgentToolScopes.setDefaultNarrow(conversationId)
        SubAgentChildren.register(
            conversationId,
            SubAgentChildren.Entry(scope.runId, scope.plan.systemPrompt, scope.plan.maxTokensPerRun, scope.shellFrom),
        )
    }

    /** True only when every piece of [plan]'s scope is in place for [conversationId]. */
    fun isArmed(conversationId: Uuid, plan: SubAgentChildPlan): Boolean =
        HeadlessConversations.shouldAutoApprove(conversationId) &&
            HeadlessConversations.isUnattendedOnly(conversationId) &&
            SubAgentToolScopes.isScoped(conversationId) &&
            ToolRuntimeLimits.effectiveMaxToolSteps(conversationId.toString()) == plan.maxTrips &&
            SubAgentChildren.entry(conversationId)?.systemPrompt == plan.systemPrompt

    /** The one way to send into an existing child again: arm it, check it, then [send]. */
    suspend fun resume(conversationId: Uuid, scope: Scope, send: suspend () -> Unit) {
        arm(conversationId, scope)
        check(isArmed(conversationId, scope.plan)) { "sub-agent chat $conversationId is not fully scoped; nothing was sent" }
        send()
    }

    fun disarm(conversationId: Uuid) {
        HeadlessConversations.unmark(conversationId)
        SubAgentToolScopes.remove(conversationId)
        ToolRuntimeLimits.clearConversationMaxToolSteps(conversationId.toString())
        SubAgentChildren.remove(conversationId)
    }
}

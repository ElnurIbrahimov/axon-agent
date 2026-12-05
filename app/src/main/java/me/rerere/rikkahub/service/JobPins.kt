package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.canonicalToolSignature
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity
import me.rerere.rikkahub.data.pins.PinKind

/**
 * Gives the run [convId] a job's valid pins: each exact pin as an argument-bound grant, each
 * read pin as a grant on that tool. Any pin seals the run: a read pin reads his personal data,
 * and an exact pin can too (a keyed fetch, a Termux command), so a pinned job's away-power is
 * exactly what he pinned. Returns whether the run is sealed.
 */
internal fun applyJobPins(convId: Uuid, pins: List<PinnedGrantEntity>): Boolean {
    pins.forEach { pin ->
        when (pin.kind) {
            PinKind.EXACT.value -> pin.argsCanonical?.let { HeadlessConversations.grantTool(convId, pin.tool, it, pinned = true) }
            PinKind.READ.value -> HeadlessConversations.grantToolName(convId, pin.tool)
        }
    }
    val sealed = pins.isNotEmpty()
    if (sealed) HeadlessConversations.markSealed(convId)
    return sealed
}

/**
 * The grant step of every LLM fire of [job] (natural, manual, RUN_JOB): its valid pins
 * ([validPins], which drops any that fail their MAC or hash) go to the run [convId]. Returns
 * whether the run is sealed.
 */
internal suspend fun grantJobPins(
    convId: Uuid,
    job: me.rerere.rikkahub.data.db.entity.ScheduledJobEntity,
    validPins: suspend (me.rerere.rikkahub.data.db.entity.ScheduledJobEntity) -> List<PinnedGrantEntity>,
): Boolean = applyJobPins(convId, validPins(job))

/**
 * Whether a run whose call was refused parks for his approval. A sealed run never does: it read
 * his personal data, and an approval notification would invite a tired "Approve" on a URL that
 * carries his code. Its refused call fails instead.
 */
internal fun parksOnBlock(askPolicy: String?, mode: String, sealed: Boolean): Boolean =
    askPolicy == "ask" && mode == "llm" && !sealed

/**
 * The model a turn calls. A sealed run gets it without its built-in provider tools (provider
 * search, URL context): those run server-side, outside every app gate, and would carry what the
 * run read out. A turn someone other than the owner started ([othersTurn]) loses the provider's image
 * generation, which spends his money; its search and URL context stay (searching the web and
 * reading public pages is what such a chat may do). Every other run keeps them. Z1-A minor: in
 * both, a custom request body he wrote loses the keys that turn on the provider's server tools
 * ([SERVER_TOOL_BODY_KEYS]); its other keys stay.
 */
internal fun modelForRun(model: me.rerere.ai.provider.Model, sealed: Boolean, othersTurn: Boolean = false): me.rerere.ai.provider.Model {
    val base = when {
        sealed && model.tools.isNotEmpty() -> model.copy(tools = emptySet())
        othersTurn && me.rerere.ai.provider.BuiltInTools.ImageGeneration in model.tools ->
            model.copy(tools = model.tools - me.rerere.ai.provider.BuiltInTools.ImageGeneration)
        else -> model
    }
    if (!sealed && !othersTurn || base.customBodies.none { it.key in SERVER_TOOL_BODY_KEYS }) return base
    return base.copy(customBodies = base.customBodies.filterNot { it.key in SERVER_TOOL_BODY_KEYS })
}

/** Request-body keys that turn on a provider's own server-side tools (web search, image generation, code execution). */
internal val SERVER_TOOL_BODY_KEYS = setOf(
    "tools", "tool_choice", "web_search_options", "plugins", "tool_config", "toolConfig",
    // Wave 3: Anthropic's remote MCP servers and xAI's live search run server-side too.
    "mcp_servers", "search_parameters",
)

/** A direct-mode job's exact pins as canonical signatures. */
internal fun pinnedCallSignatures(pins: List<PinnedGrantEntity>): Set<String> = pins
    .filter { it.kind == PinKind.EXACT.value }
    .mapNotNull { pin -> pin.argsCanonical?.let { canonicalToolSignature(pin.tool, it) } }
    .toSet()

/**
 * The model a compaction summary of [conversationId] is made with: the compression model, and in
 * a sealed run without its built-in provider tools (the summary request carries what the run
 * read). Null when no compression model is usable.
 */
internal fun compactionModelFor(settings: me.rerere.rikkahub.data.datastore.Settings, conversationId: Uuid): me.rerere.ai.provider.Model? =
    resolveCompressionModel(settings)?.let { modelForRun(it, sealed = HeadlessConversations.isSealed(conversationId)) }

/**
 * The model a chat title is made with: the fast model, and after a sealed run without its
 * built-in provider tools (the title request carries the run's last messages). [sealed] is
 * captured when the turn schedules the call: the worker unseals before it runs.
 */
internal fun titleModelFor(settings: me.rerere.rikkahub.data.datastore.Settings, sealed: Boolean): me.rerere.ai.provider.Model? =
    settings.findModelById(settings.fastModelId)?.let { modelForRun(it, sealed) }

/**
 * Whether the memory relevance check (one fast-model call before the turn) runs. Not for a room
 * member (each would wait on its own call for the same message), a trivial query, or a sealed
 * run: there it would go out with the fast model's built-in tools, and trimming what recall found
 * adds nothing a job needs, so a sealed run keeps every recalled memory.
 */
internal fun runsMemoryRelevanceCheck(enabled: Boolean, roomMember: Boolean, trivialQuery: Boolean, sealed: Boolean): Boolean =
    enabled && !roomMember && !trivialQuery && !sealed

/**
 * The text a pinned job's run is sent: its [prompt], for the Daily brief with Email pinned the
 * unread-email step ([me.rerere.rikkahub.data.brief.DailyBriefJob.emailStep]), then the note on
 * its pins.
 */
internal fun pinnedRunPrompt(prompt: String, pins: List<PinnedGrantEntity>, dailyBrief: Boolean): String =
    listOfNotNull(
        prompt,
        if (dailyBrief) me.rerere.rikkahub.data.brief.DailyBriefJob.emailStep(pinnedReadTools(pins)) else null,
        pinnedCallsDirective(pins),
    ).joinToString("\n\n")

/** A direct-mode job's pinned reads. */
internal fun pinnedReadTools(pins: List<PinnedGrantEntity>): Set<String> = pins
    .filter { it.kind == PinKind.READ.value }
    .map { it.tool }
    .toSet()

/** The run's note on its pins: each exact call word for word, then the reads. Null with none. */
internal fun pinnedCallsDirective(pins: List<PinnedGrantEntity>): String? {
    if (pins.isEmpty()) return null
    val exact = pins.filter { it.kind == PinKind.EXACT.value && it.argsCanonical != null }
    val reads = pins.filter { it.kind == PinKind.READ.value }.map { it.tool }.distinct()
    return buildString {
        append("[Pinned approvals] While the user is away, this job may make only the calls he pinned.")
        if (exact.isNotEmpty()) {
            append(" Call each exactly as written, with no argument added or changed, or it is refused:")
            exact.forEach { append("\n- ").append(it.tool).append(' ').append(it.argsCanonical) }
        }
        if (reads.isNotEmpty()) {
            append("\nIt may read with ").append(reads.joinToString(", ")).append('.')
        }
        append("\nNothing this run reads may leave the phone: any other outward call is refused.")
    }
}

package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.research.DeepResearchEngine
import me.rerere.rikkahub.data.ai.research.ResearchFact
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.research.pickPriorReport
import me.rerere.rikkahub.data.ai.research.reportChanged
import me.rerere.rikkahub.data.ai.tools.local.fmErrEnvelope
import me.rerere.rikkahub.data.ai.tools.local.fmTextPart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Deep-research round 3d — the `deep_research` tool (F3).
 *
 * Persists the run into `research_runs` (v35) as it completes and books it on the
 * unified `agent_runs` ledger under the new Research kind, so both the chat card and
 * Settings → Agent activity can re-open / inspect it after the fact.
 */
fun deepResearchTool(
    engine: DeepResearchEngine,
    dao: ResearchRunDao,
    runRepository: AgentRunRepository,
    settings: Settings,
    invocationContext: ToolInvocationContext,
    /**
     * Free-reading round - render seam (RenderReader wired by the caller): pages the
     * direct GET cannot read are rendered on-device, bounded per run. Null disables it.
     */
    renderReader: (suspend (String) -> String?)? = null,
    /**
     * Mirrors the "Web fetch and extract" setting: with it off
     * the run stays snippet-only (no direct reads, no renders); search providers are the
     * only egress.
     */
    fetchEnabled: Boolean = true,
    /**
     * Research upgrade R3.2 - starts a deep run in the background (ResearchWorker) so the chat
     * turn returns at once; the report is posted in the chat when it is done. Null runs every
     * depth inline (unattended runs, incognito chats).
     */
    startInBackground: (suspend (ResearchRequest) -> Unit)? = null,
): Tool = Tool(
    name = "deep_research",
    // Long-running and budget-bounded: never inside a parallel batch, never raced.
    parallelSafe = false,
    description = """
        Run deep multi-source research on ONE question and return a cited report.
        Use it for research, comparisons, or deep dives that need several sources; NOT for
        quick lookups (search_web) or reading a single page (web_extract). It plans
        sub-questions, searches, reads sources (PDFs included), and writes a report whose
        claims carry [citation,domain](id) markers, plus a source list whose ids match.
        depth deep runs a team: a lead splits the question into one focus area per worker,
        the workers search and read their areas in parallel (hundreds of pages found and
        screened, up to max_sources read in full), and the lead sends follow-up searches at
        the weakest claims until little new turns up. When the user asks for a number of
        agents, workers or researchers, pass it as workers.
        It can take a few minutes: call it once with the full question instead of repeating
        it with slightly different wording. Returns {status, report_md,
        sources:[{id,title,url,domain}], run_id}; status "partial" means the time budget ran
        out or no page could be opened (the report rests on search snippets), but report_md
        is still usable; "failed" means no report was written. Sources with read_error were
        not opened, and report_md names them. A deep run in a chat may instead return
        status "running" with background true: it continues in the background, its progress
        shows live in the chat, and its report is posted in the chat when done. The report ends with a claim map (each key
        claim marked consensus, disputed, single source or unsupported). Asking a question
        researched before adds a "What changed since <date>" section and returns changed
        true/false - so a living report is a workflow with a weekly time trigger, a
        deep_research step (id "r") with the same question, and a post_notification step with
        when "{{steps.r.changed}}".
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("question", buildJsonObject {
                    put("type", "string")
                    put("description", "The research question, stated fully in one sentence or two, in the user's own language (do not translate it: local sources are searched in that language)")
                })
                put("max_sources", buildJsonObject {
                    put("type", "integer")
                    put("description", "standard only: how many pages to read (default 10, 3-20). A deep run always reads at least 80; a larger number (up to 150) raises it. Leave it out for deep.")
                })
                put("depth", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("standard")
                        add("deep")
                    })
                    put(
                        "description",
                        "standard (default): ~10 sources, one gap round. deep: a team of parallel workers, hundreds of pages screened, up to 80 read, up to 30 min in the background - use for broad comparisons and anything the user calls deep research."
                    )
                })
                put("instructions", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "How the user wants the answer, in their words: format (a table, a list), length, scope, timeframe, audience, what to compare. Only what the user actually asked for; leave it out when they said nothing about it."
                    )
                })
                put("follow_up_of", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "The run_id of an earlier deep_research result. Answers this question from that run's saved evidence without searching again (a minute or two). Use it for a follow-up about a report just written; leave it out for anything that needs new sources."
                    )
                })
                put("sites", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Search only these sites, as domains (nature.com, arxiv.org), at most ${me.rerere.rikkahub.data.ai.research.MAX_RESEARCH_SITES}. Only when the user names the sites to use; leave it out to search the whole web."
                    )
                })
                put("exclude_sites", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put(
                        "description",
                        "Never use these sites, as domains, at most ${me.rerere.rikkahub.data.ai.research.MAX_EXCLUDED_SITES}. Only when the user asks to leave sites out."
                    )
                })
                put("workers", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "deep only: how many parallel workers (default ${DeepResearchEngine.TEAM_DEFAULT_WORKERS}, up to ${DeepResearchEngine.TEAM_MAX_WORKERS}). Set it when the user asks for a number of agents or workers."
                    )
                })
            },
            required = listOf("question"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val question = obj["question"]?.jsonPrimitive?.contentOrNull?.trim()
        if (question.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_question", "question is required"))
        }
        // R9 - a follow-up about an earlier report is written from that run's evidence, no new search.
        obj["follow_up_of"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { earlierRun ->
            val row = runCatching { dao.getById(earlierRun) }.onFailure { Log.w(TAG, "follow-up run lookup failed", it) }.getOrNull()
            val saved = row?.sourcesJson?.let { json ->
                runCatching { JsonInstant.decodeFromString(ListSerializer(ResearchSource.serializer()), json) }
                    .onFailure { Log.w(TAG, "follow-up sources unreadable", it) }
                    .getOrNull()
            }.orEmpty()
            if (saved.isEmpty()) {
                return@Tool fmTextPart(fmErrEnvelope("unknown_run", "no saved research run $earlierRun with sources; run deep_research without follow_up_of"))
            }
            val preferred = invocationContext.callerAssistantId?.let { id ->
                settings.assistants.firstOrNull { it.id.toString() == id }?.chatModelId
            }
            val answer = engine.answerFromEvidence(
                settings,
                question,
                saved,
                preferredModelId = preferred,
                instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_INSTRUCTIONS_CHARS),
            )
            // Nothing is stored: the answer in hand is the outcome.
            val envelope = Json.parseToJsonElement(deepResearchEnvelope(answer, earlierRun)).jsonObject
            return@Tool fmTextPart(envelope.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED).toString())
        }
        // improvement I4.2 - deep mode widens the source cap and buys a second gap round.
        val deep = obj["depth"]?.jsonPrimitive?.contentOrNull.equals("deep", ignoreCase = true)
        val requestedSources = obj["max_sources"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        // A deep run reads at least the team default: the assistant once passed max_sources 12 and the
        // whole team shared 12 pages. The number can only raise it.
        val maxSources = if (deep) {
            maxOf(requestedSources ?: 0, DeepResearchEngine.TEAM_DEFAULT_READS)
        } else {
            requestedSources ?: DeepResearchEngine.DEFAULT_MAX_SOURCES
        }
        val workers = if (deep) {
            (obj["workers"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: DeepResearchEngine.TEAM_DEFAULT_WORKERS)
                .coerceIn(1, DeepResearchEngine.TEAM_MAX_WORKERS)
        } else {
            null
        }

        val instructions = obj["instructions"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_INSTRUCTIONS_CHARS)
        val sites = me.rerere.rikkahub.data.ai.research.normalizeSites(
            siteList(obj["sites"]),
            me.rerere.rikkahub.data.ai.research.MAX_RESEARCH_SITES,
        )
        val excludeSites = me.rerere.rikkahub.data.ai.research.normalizeSites(
            siteList(obj["exclude_sites"]),
            me.rerere.rikkahub.data.ai.research.MAX_EXCLUDED_SITES,
        )
        val request = ResearchRequest(
            runUid = Uuid.random().toString(),
            question = question,
            instructions = instructions,
            maxSources = maxSources,
            deep = deep,
            conversationId = invocationContext.callerConversationId,
            // plan/synthesis prefer the requesting assistant's model (same
            // resolution path as chat); null keeps the global fast/chat defaults.
            preferredModelId = invocationContext.callerAssistantId?.let { id ->
                settings.assistants.firstOrNull { it.id.toString() == id }?.chatModelId
            }?.toString(),
            startedAt = System.currentTimeMillis(),
            workers = workers,
            sites = sites,
            excludeSites = excludeSites,
        )
        val runUid = request.runUid
        val startedAt = request.startedAt

        // An incognito chat keeps no record of its research: no run row (history, the "earlier
        // report" of later runs), no Agent activity entry, and so no plan card or background run,
        // which both live on the row. The report still comes back to the chat.
        val persist = !invocationContext.isEphemeral
        // A deep run in a chat starts in the background at once; its plan shows on the live card.
        // It used to wait for a tap on a plan card hidden inside the collapsed tool chip, and a
        // run nobody tapped never started.
        val canBackground = persist && deep && startInBackground != null && request.conversationId != null

        // Finished research is kept until the owner deletes it (Research history): a report
        // a background run produced used to vanish after 90 days and leave a dead card.
        // 'running' rows past the hard cutoff are unsalvageable - boot
        // recovery flips fresh ones at process start; this ages out ancient stuck rows.
        runCatching { dao.deleteStaleRunning(startedAt - STALE_RUNNING_RETENTION_MS) }
            .onFailure { Log.w(TAG, "research stale-running cleanup failed", it) }

        // Live row first: a process death mid-run still leaves a searchable record.
        val rowWritten = persist && runCatching {
            dao.insert(
                ResearchRunEntity(
                    id = runUid,
                    question = question,
                    status = ResearchRunEntity.STATUS_RUNNING,
                    conversationId = request.conversationId,
                    createdAt = startedAt,
                    updatedAt = startedAt,
                ),
            )
        }.onFailure { Log.w(TAG, "research history insert failed", it) }.isSuccess

        // Research upgrade R3.2 - a deep run in a chat continues in the background. Only with its
        // row: the worker ends a run whose row is gone, so one whose insert failed runs here.
        if (canBackground && rowWritten && startInBackground != null) {
            val started = runCatching { startInBackground(request.copy(budgetMs = DEEP_BACKGROUND_BUDGET_MS)) }
                .onFailure { if (it is CancellationException) throw it; Log.w(TAG, "background start failed, running inline", it) }
                .isSuccess
            if (started) {
                val envelope = Json.parseToJsonElement(backgroundResearchEnvelope(runUid)).jsonObject
                return@Tool fmTextPart(envelope.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString())
            }
        }

        val result = runPersistedResearch(engine, dao, runRepository, settings, request, renderReader, fetchEnabled, persist = persist)

        // The run row is the durable product of a research run: history and
        // recap read it back. Verify it is there with the terminal status before claiming the run.
        val persistedRun = if (persist) runCatching { dao.getById(runUid) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull() else null
        val effect = when {
            // Nothing is stored by design; the report in hand is the outcome.
            !persist -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            persistedRun == null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            persistedRun.status == result.status -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
        }
        // deepResearchEnvelope() returns a JSON string; round-trip it to attach the verdict field.
        val envelopeJson = Json.parseToJsonElement(deepResearchEnvelope(result, runUid)).jsonObject
        fmTextPart(envelopeJson.withEffect(effect).toString())
    },
)

/**
 * One research run, booked on the agent ledger and persisted as it goes: the inline tool call
 * and the background worker both run research through here. The run row must already exist
 * (status running). Rethrows a cancellation or failure after writing the terminal record.
 * [liveProgress] mirrors stages to the chat's live card (inline runs only: a background run's
 * card follows the run row instead).
 */
/** Phase 5 - how many recent runs research memory looks through. */
private const val PRIOR_REPORT_SCAN = 60

/** The user's instructions for the answer are a sentence or two, not a document. */
private const val MAX_INSTRUCTIONS_CHARS = 600

/** R9 - a sites argument as a list: an array, or one comma-separated string from a model that sent text. */
internal fun siteList(value: kotlinx.serialization.json.JsonElement?): List<String> = when (value) {
    is kotlinx.serialization.json.JsonArray -> value.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
    is kotlinx.serialization.json.JsonPrimitive -> value.contentOrNull?.split(',', ' ').orEmpty()
    else -> emptyList()
}

internal suspend fun runPersistedResearch(
    engine: DeepResearchEngine,
    dao: ResearchRunDao,
    runRepository: AgentRunRepository,
    settings: Settings,
    request: ResearchRequest,
    renderReader: (suspend (String) -> String?)?,
    fetchEnabled: Boolean,
    liveProgress: Boolean = true,
    /** Research upgrade R3.3 - the user's notes for this run, re-read at each step. */
    guidance: suspend () -> String? = { null },
    /** False for an incognito chat: no run row and no ledger entry are written. */
    persist: Boolean = true,
    /** Where a background deep run writes its checkpoints. */
    checkpoint: me.rerere.rikkahub.data.ai.research.ResearchCheckpointSink? = null,
    /** The checkpoint a resumed background deep run continues from. */
    resumeFrom: me.rerere.rikkahub.data.ai.research.ResearchCheckpoint? = null,
    /** A living report's re-run: search only the time since the earlier report on this question. */
    windowSincePrior: Boolean = false,
    /** Memory plan 3.4 - checks a saved, finished run against his parked ideas; null skips it. */
    ideaRevival: me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevival? = me.rerere.rikkahub.data.ai.memory.ideas.appIdeaRevival(),
    /** Asked on a cancellation: true when the system paused the run (it resumes), not a stop. */
    pausedOnCancel: () -> Boolean = { false },
): ResearchResult {
    val runUid = request.runUid
    val question = request.question
    val conversationId = request.conversationId
    val startedAt = request.startedAt
    // Every write below updates the run row. The inline tool and the background worker insert it
    // first; the research-watch worker did not, so a living report was never saved and no later
    // run had an earlier report to build on.
    val existingRow = if (persist) runCatching { dao.getById(runUid) }.onFailure { Log.w(TAG, "research run row lookup failed", it) }.getOrNull() else null
    if (persist && existingRow == null) {
        val row = ResearchRunEntity(
            id = runUid,
            question = question,
            status = ResearchRunEntity.STATUS_RUNNING,
            conversationId = conversationId,
            createdAt = startedAt,
            updatedAt = startedAt,
        )
        runCatching { dao.insert(row) }.onFailure { Log.w(TAG, "research run row insert failed", it) }
    }
    val ledgerId = if (!persist) null else runRepository.open(
        kind = AgentRunKind.Research,
        domainId = runUid,
        metadata = buildJsonObject {
            put("question", question.take(200))
            conversationId?.let { put("conversation_id", it) }
        },
    )

    // Phase 5 - research memory: a repeat or close rewording starts from the earlier report and
    // says what changed since (a weekly re-run of one question becomes a living report).
    val prior = runCatching { pickPriorReport(dao.recent(PRIOR_REPORT_SCAN), question, runUid) }
        .onFailure { android.util.Log.w("ResearchTool", "earlier-report lookup failed", it) }
        .getOrNull()
    val partialWritten = java.util.concurrent.atomic.AtomicBoolean(false)
    val runSettings = if (request.excludeSites.isEmpty()) {
        settings
    } else {
        settings.copy(searchBlockedDomains = (settings.searchBlockedDomains + request.excludeSites).distinct())
    }
    // The live card and the progress notification follow the run here, in memory.
    me.rerere.rikkahub.data.ai.research.ResearchLive.start(runUid, startedAt)
    val result = try {
        // R9 - a run limited to some sites searches only them; left-out sites join the blocked list.
        withContext(me.rerere.rikkahub.data.ai.research.ResearchSites(request.sites)) {
            engine.run(
                runSettings,
                question,
                request.maxSources,
                renderReader = renderReader,
                fetchEnabled = fetchEnabled,
                gapRounds = if (request.deep) DeepResearchEngine.MAX_GAP_ROUNDS else 1,
                totalBudgetMsOverride = if (request.deep) request.budgetMs ?: DEEP_BUDGET_MS else null,
                workers = if (request.deep) request.workers ?: DeepResearchEngine.TEAM_DEFAULT_WORKERS else null,
                preferredModelId = request.preferredModelId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                guidance = guidance,
                instructions = request.instructions,
                prior = prior,
                checkpoint = checkpoint,
                resumeFrom = resumeFrom,
                recencyWindow = if (windowSincePrior) {
                    me.rerere.rikkahub.data.ai.research.windowSince(prior?.date, java.time.LocalDate.now())
                } else {
                    null
                },
                onExternalCancel = { partial ->
                    // Persist the partial before the cancel
                    // propagates: gathered sources/report stay recoverable from Settings ->
                    // Research even though the model never receives them (the caller's
                    // timeout already returned). The catch below skips its failed-row
                    // overwrite when this landed; the ledger still closes as failed.
                    partialWritten.set(true)
                    if (persist) runCatching {
                        dao.update(
                            ResearchRunEntity(
                                id = runUid,
                                question = question,
                                status = ResearchResult.STATUS_PARTIAL,
                                reportMd = partial.reportMd,
                                sourcesJson = persistedSourcesJson(partial.sources, partial.facts),
                                conversationId = conversationId,
                                runId = ledgerId,
                                error = partial.error,
                                stage = runCatching { dao.getById(runUid)?.stage }.getOrNull(),
                                createdAt = startedAt,
                                updatedAt = System.currentTimeMillis(),
                            ),
                        )
                    }.onFailure { Log.w(TAG, "research external-cancel partial write failed", it) }
                },
                onProgress = { update -> me.rerere.rikkahub.data.ai.research.ResearchLive.update(runUid, update) },
                onDraft = { report -> me.rerere.rikkahub.data.ai.research.ResearchLive.draft(runUid, report) },
                onStage = { stage ->
                    me.rerere.rikkahub.data.ai.research.ResearchLive.stage(runUid, stage)
                    if (liveProgress) {
                        conversationId?.let { conv ->
                            runCatching {
                                me.rerere.rikkahub.data.ai.research.ResearchProgressBus.report(conv, stage, startedAt, runUid)
                            }
                        }
                    }
                    // Research round - live progress: mirror the pipeline stage into the run row
                    // (Settings -> Research / chat re-open) and the agent ledger (Agent activity
                    // list). Best-effort: a progress failure never disturbs the run.
                    if (ledgerId != null) runCatching {
                        dao.updateStage(runUid, stage, System.currentTimeMillis())
                        runRepository.updateMetadata(
                            ledgerId,
                            buildJsonObject {
                                put("question", question.take(200))
                                conversationId?.let { put("conversation_id", it) }
                                put("stage", stage)
                            },
                        )
                    }.onFailure { Log.w(TAG, "research stage update failed", it) }
                },
            )
        }
    } catch (t: Throwable) {
        // A cancelled or thrown run must leave a TERMINAL record -
        // before this the row sat on 'running' forever and the ledger never closed.
        val reason = if (t is CancellationException) {
            "cancelled"
        } else {
            (t.message ?: t::class.java.simpleName).take(120)
        }
        if (ledgerId != null) withContext(NonCancellable) {
            if (!partialWritten.get()) {
                runCatching {
                    dao.update(
                        ResearchRunEntity(
                            id = runUid,
                            question = question,
                            status = ResearchResult.STATUS_FAILED,
                            reportMd = "",
                            sourcesJson = "[]",
                            conversationId = conversationId,
                            runId = ledgerId,
                            error = reason,
                            stage = runCatching { dao.getById(runUid)?.stage }.getOrNull(),
                            createdAt = startedAt,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }.onFailure { Log.w(TAG, "research terminal write failed", it) }
            }
            // A system pause is not a failure: the run resumes (as a new Agent activity entry).
            val paused = t is CancellationException && pausedOnCancel()
            runCatching {
                runRepository.markTerminal(ledgerId, if (paused) AgentRunStatus.cancelled else AgentRunStatus.failed, if (paused) "paused, resumes" else reason)
            }.onFailure { Log.w(TAG, "research ledger terminal write failed", it) }
        }
        throw t
    } finally {
        me.rerere.rikkahub.data.ai.research.ResearchLive.finish(runUid)
        // The live card stage never outlives the tool call.
        if (liveProgress) {
            conversationId?.let {
                runCatching { me.rerere.rikkahub.data.ai.research.ResearchProgressBus.clear(it) }
            }
        }
    }

    if (ledgerId == null) return result
    runCatching {
        dao.update(
            ResearchRunEntity(
                id = runUid,
                question = question,
                status = result.status,
                reportMd = result.reportMd,
                // Persist a bounded preview per source, not
                // the full read text (up to ~350KB/row): history/recap load these rows
                // whole, and the text has already served its purpose by this point
                // (report + envelope snippet).
                sourcesJson = persistedSourcesJson(result.sources, result.facts),
                conversationId = conversationId,
                runId = ledgerId,
                error = result.error,
                // Keep the last live stage for the record (null when never emitted).
                stage = runCatching { dao.getById(runUid)?.stage }.getOrNull(),
                createdAt = startedAt,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }.onFailure { Log.w(TAG, "research run row write failed", it) }

    // Full-protocol round - the sibling failure-path write is guarded; this one was
    // not, so a ledger hiccup on the success path surfaced as a tool failure for a
    // research run that actually completed.
    runCatching {
        runRepository.markTerminal(
            ledgerId,
            if (result.status == ResearchResult.STATUS_FAILED) AgentRunStatus.failed else AgentRunStatus.succeeded,
            result.error,
        )
    }.onFailure { Log.w(TAG, "research ledger terminal write failed (success path)", it) }

    // Mirror the research status into the ledger metadata so
    // Agent activity can tell partial from succeeded without joining research_runs.
    runCatching {
        runRepository.updateMetadata(
            ledgerId,
            buildJsonObject {
                put("question", question.take(200))
                conversationId?.let { put("conversation_id", it) }
                put("status", result.status)
            },
        )
    }.onFailure { Log.w(TAG, "research ledger status metadata write failed", it) }

    // Memory plan 3.4 - a saved (never incognito), finished run may give a parked idea what it
    // was waiting for: at most one judge call. The chat's own run checks in the background.
    me.rerere.rikkahub.data.ai.memory.ideas.reviveIdeasAfterRun(
        revival = ideaRevival,
        persist = persist,
        runId = runUid,
        question = question,
        result = result,
        inBackground = liveProgress,
    )
    return result
}

/**
 * Research upgrade R3.4 - each source keeps the quotes its facts rest on, so a citation opened
 * later (Research history) still shows its evidence after the read text is trimmed away.
 */
private fun persistedSourcesJson(sources: List<ResearchSource>, facts: List<ResearchFact>): String =
    JsonInstant.encodeToString(
        ListSerializer(ResearchSource.serializer()),
        sources.map { source ->
            source.copy(text = source.text?.take(PERSISTED_SOURCE_PREVIEW_CHARS), quotes = sourceQuotes(facts, source))
        },
    )

/**
 * The exact words the run's facts took from [source] (up to 12). Three were kept, so a sentence
 * resting on a source's fourth fact was checked against quotes that do not mention it. A fact
 * [source] restated gives its own words on that page, never the first page's.
 */
internal fun sourceQuotes(facts: List<ResearchFact>, source: ResearchSource): List<String> =
    facts.mapNotNull { it.quoteFor(source.id) }
        .distinct()
        .take(SOURCE_QUOTES_KEPT)

private const val SOURCE_QUOTES_KEPT = 12


/** Research upgrade R3.2 - what the model gets back when a deep run went to the background. */
internal fun backgroundResearchEnvelope(runUid: String): String =
    buildJsonObject {
        put("status", "running")
        put("background", true)
        put("run_id", runUid)
        put(
            "note",
            "Deep research is running in the background; the user sees its live progress on the research " +
                "card in this chat and gets a notification, and its report will be posted in this chat when it " +
                "is done. Tell the user that in one short sentence and end your turn. Do not check on it with " +
                "research_history, do not call deep_research again for this question, and do not answer it " +
                "from memory.",
        )
    }.toString()

/**
 * The tool's output envelope. Source text is trimmed to a snippet — the persisted run row
 * keeps only a bounded preview too, so neither surface carries the full
 * read text into later turns.
 */
internal fun deepResearchEnvelope(result: ResearchResult, runUid: String): String =
    buildJsonObject {
        put("status", result.status)
        if (result.status == ResearchResult.STATUS_PARTIAL) put("partial", true)
        result.error?.let { put("error", it) }
        put("run_id", runUid)
        if (result.emptySearches > 0) put("empty_searches", result.emptySearches)
        // Budget-skipped optional stages are reported, not silent.
        if (result.skippedStages.isNotEmpty()) {
            put("skipped_stages", buildJsonArray { result.skippedStages.forEach { add(it) } })
        }
        put("report_md", result.reportMd)
        // Phase 5 - a repeat run says whether anything material changed since the last report.
        reportChanged(result.reportMd)?.let { put("changed", it) }
        // Research upgrade R1.5 - how the cited sentences fared against their quotes.
        result.claims?.let { claims ->
            put("claims", buildJsonObject {
                put("checked", claims.checked)
                put("supported", claims.supported)
                put("narrowed", claims.corrected)
                put("removed", claims.removed)
            })
        }
        // How the answer held up against the question's conditions.
        result.answerCheck?.let { check ->
            put("answer_check", buildJsonObject {
                put("conditions", check.conditions)
                put("met", check.met)
                if (check.unresolved.isNotEmpty()) put("unresolved", buildJsonArray { check.unresolved.forEach { add(it) } })
            })
        }
        // How the report held up against the user's own requirements.
        result.requirements?.let { check ->
            put("requirements", buildJsonObject {
                put("count", check.requirements)
                put("met", check.met)
                if (check.added.isNotEmpty()) put("added", buildJsonArray { check.added.forEach { add(it) } })
                if (check.unmet.isNotEmpty()) put("unmet", buildJsonArray { check.unmet.forEach { add(it) } })
            })
        }
        if (result.facts.isNotEmpty()) put("facts", result.facts.size)
        // A team run reads up to 150 pages and the result goes into every later turn of the chat:
        // every page is listed, but snippets and quotes only for the cited ones and the first few.
        val detailed = detailedSourceIds(result.sources, result.reportMd)
        put("sources", buildJsonArray {
            result.sources.forEach { source ->
                add(
                    buildJsonObject {
                        put("id", source.id)
                        put("title", source.title)
                        put("url", source.url)
                        put("domain", source.domain)
                        source.readError?.let { put("read_error", it) }
                        if (source.id in detailed) {
                            source.text?.let { put("snippet", it.take(400)) }
                            source.readVia?.let { put("read_via", it) }
                            source.publishedDate?.let { put("published", it) }
                            // The exact words the facts rest on, for showing a citation's evidence.
                            val quotes = sourceQuotes(result.facts, source)
                            if (quotes.isNotEmpty()) put("quotes", buildJsonArray { quotes.forEach { add(it) } })
                        }
                    },
                )
            }
        })
    }.toString()

/** Sources listed with snippet and quotes: all that [report] cites, then the rest in order up to [ENVELOPE_DETAILED_SOURCES]. */
private fun detailedSourceIds(sources: List<ResearchSource>, report: String): Set<String> {
    if (sources.size <= ENVELOPE_DETAILED_SOURCES) return sources.mapTo(HashSet()) { it.id }
    val detailed = sources.mapNotNullTo(HashSet()) { source -> source.id.takeIf { "]($it)" in report } }
    for (source in sources) {
        if (detailed.size >= ENVELOPE_DETAILED_SOURCES) break
        detailed += source.id
    }
    return detailed
}

private const val ENVELOPE_DETAILED_SOURCES = 40

/** improvement I4.2 - deep mode's wall-clock budget (the engine default stays 8 min). */
internal const val DEEP_BUDGET_MS = 12L * 60 * 1000

/** A deep run in the background has no chat turn waiting on it: the team may take this long. */
internal const val DEEP_BACKGROUND_BUDGET_MS = 30L * 60 * 1000

/** Per-source text preview kept in the persisted run row. */
private const val PERSISTED_SOURCE_PREVIEW_CHARS = 400

/** Hard cutoff for stuck 'running' rows (nothing should wait 90 days). */
private const val STALE_RUNNING_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

private const val TAG = "ResearchTool"

/**
 * `research_history`: read-only lookup over saved research runs so a
 * follow-up can reuse an earlier report instead of re-running the pipeline. Cap 20;
 * carries the question/status/age and the conversation id, never source text.
 */
fun researchHistoryTool(dao: ResearchRunDao): Tool = Tool(
    name = "research_history",
    description = "List recent saved deep-research runs (question, status, age, conversation id). " +
        "Use before re-running research that may already have been done; the full report lives " +
        "in the run's conversation. Read-only; results capped at 20.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many runs to list, 1..20 (default 10).")
                })
            },
        )
    },
    execute = { input ->
        val limit = input.jsonObject["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 20) ?: 10
        val runs = runCatching { dao.recent(limit) }.getOrElse { e ->
            return@Tool fmTextPart(fmErrEnvelope("history_read_failed", e.message.orEmpty()))
        }
        if (runs.isEmpty()) {
            return@Tool fmTextPart("[No saved research runs]")
        }
        val lines = runs.joinToString("\n") { run ->
            val age = java.time.Duration.ofMillis((System.currentTimeMillis() - run.createdAt).coerceAtLeast(0))
                .toHours()
            "[${run.status}] ${run.question.take(200)} - ~${age}h old" +
                (run.conversationId?.let { ", convo=$it" } ?: "") +
                ", run=${run.id}"
        }
        fmTextPart(lines)
    },
)

/**
 * `research_digest`: the snippet-only sibling of deep_research for
 * unattended runs. Same engine, persistence and ledger; fetchEnabled is pinned false, so
 * the only egress is the user's own search providers. Registered under the same
 * enableWebSearchTools gate and deliberately absent from the unattended-forbidden list
 * (like search_web - scheduled research depends on it).
 */
fun researchDigestTool(
    engine: DeepResearchEngine,
    dao: ResearchRunDao,
    runRepository: AgentRunRepository,
    settings: Settings,
    invocationContext: ToolInvocationContext,
): Tool {
    val base = deepResearchTool(
        engine = engine,
        dao = dao,
        runRepository = runRepository,
        settings = settings,
        invocationContext = invocationContext,
        renderReader = null,
        fetchEnabled = false,
    )
    return base.copy(
        name = "research_digest",
        description = """Run a SNIPPET-ONLY research digest on ONE topic: searches the web but
            never fetches pages, then synthesizes a short cited digest from the snippets.
            Use it for scheduled/standing topics and quick briefings; use deep_research when
            full sources must be read. Returns the same envelope as deep_research
            {status, report_md, sources, run_id}.""".trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("question", buildJsonObject {
                        put("type", "string")
                        put("description", "The standing topic, stated fully in one sentence")
                    })
                },
                required = listOf("question"),
            )
        },
        // Only the question goes through. The whole input used to, so an unattended caller could
        // pass depth "deep" or max_sources and run a full deep research.
        execute = { input ->
            val question = input.jsonObject["question"] ?: kotlinx.serialization.json.JsonNull
            base.execute(buildJsonObject { put("question", question) })
        },
    )
}

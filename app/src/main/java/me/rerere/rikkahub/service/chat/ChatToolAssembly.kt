package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER
import me.rerere.rikkahub.service.closeStaleApprovedTools
import me.rerere.rikkahub.service.afterPreviousGeneration
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.service.cancelledToolByUser
import me.rerere.rikkahub.service.closeOrphanedTools
import me.rerere.rikkahub.service.findToolCallPart
import me.rerere.rikkahub.service.replaceToolCallPart
import me.rerere.rikkahub.service.rerunTimeoutMsFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishUnresumableTools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.preferences.isWorkspaceToolName
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant

private const val TAG = "ChatService"

/**
 * The tools a chat turn gets (Phase S.5): built-in, local, MCP, workspace, skills and the research
 * tools, filtered by the assistant and the invocation. Moved out of ChatApprovalController as it
 * was: it decides what the model may call, not whether a call is approved.
 */
internal class ChatToolAssembly(private val host: ToolAssemblyHost) {

    /** F3: deep-research engine over the app's DI singletons (built once, reused). */
    private val deepResearchEngine: me.rerere.rikkahub.data.ai.research.DeepResearchEngine by lazy {
        me.rerere.rikkahub.data.ai.research.DeepResearchEngine.real(
            providerManager = host.providerManager,
            httpClient = host.okHttpClient,
            tempDir = host.context.cacheDir,
            readerUserAgent = {
                me.rerere.rikkahub.data.ai.net.ReaderAgent.resolve(
                    host.settingsStore.settingsFlow.value.networkSetting.userAgent,
                )
            },
        )
    }

    /**
     * Research upgrade R3.1 - reads one search result page for search_web. The client's call
     * timeout really ends a slow read (a coroutine timeout cannot interrupt a blocking call).
     */
    private val searchPageReader: suspend (String) -> String? by lazy {
        val client = host.okHttpClient.newBuilder()
            .callTimeout(me.rerere.rikkahub.data.ai.research.SEARCH_READ_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        val reader: suspend (String) -> String? = { url ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                me.rerere.rikkahub.data.ai.research.readViaHttp(
                    httpClient = client,
                    tempDir = host.context.cacheDir,
                    source = me.rerere.rikkahub.data.ai.research.ResearchSource("search", "", url, ""),
                    userAgent = me.rerere.rikkahub.data.ai.net.ReaderAgent.resolve(
                        host.settingsStore.settingsFlow.value.networkSetting.userAgent,
                    ),
                ).takeIf { it.readError == null }?.text
            }
        }
        reader
    }

    /** F3: `deep_research`, riding the same enableWebSearch gate as the search tools. */
    internal fun deepResearchToolFor(
        settings: Settings,
        invocationContext: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
    ): me.rerere.ai.core.Tool = me.rerere.rikkahub.data.ai.tools.deepResearchTool(
        engine = deepResearchEngine,
        dao = host.researchRunDao,
        runRepository = host.agentRunRepository,
        settings = settings,
        invocationContext = invocationContext,
        // Free-reading round - research reads fall back to an on-device render for
        // pages a plain GET cannot read (JS-built pages, soft bot walls).
        renderReader = invocationContext.callerConversationId
            ?.takeIf { settings.enableWebFetchTools }
            ?.let { callerConvId ->
                { url -> me.rerere.rikkahub.browser.RenderReader.read(host.context, callerConvId, url) }
            },
        // The "Web fetch and extract" switch also governs
        // research: with it off, no direct reads and no render fallback (search-only run).
        fetchEnabled = settings.enableWebFetchTools,
        // Research upgrade R3.2 - deep runs in a chat continue in the background; unattended
        // and incognito runs stay inline (nothing to post back into, or nothing to keep).
        startInBackground = if (!invocationContext.isHeadless && !invocationContext.isEphemeral) {
            { request -> me.rerere.rikkahub.service.ResearchWork.enqueue(host.context, request) }
        } else {
            null
        },
    )

    /** Read-only saved-research lookup (no egress, no spend). */
    internal fun researchHistoryToolFor(): me.rerere.ai.core.Tool =
        me.rerere.rikkahub.data.ai.tools.researchHistoryTool(dao = host.researchRunDao)

    /** The snippet-only digest sibling (unattended-legal). */
    internal fun researchDigestToolFor(
        settings: Settings,
        invocationContext: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
    ): me.rerere.ai.core.Tool = me.rerere.rikkahub.data.ai.tools.researchDigestTool(
        engine = deepResearchEngine,
        dao = host.researchRunDao,
        runRepository = host.agentRunRepository,
        settings = settings,
        invocationContext = invocationContext,
    )

    /**
     * Builds the tool list available to [assistant] in [conversationId]/[conversation] for
     * [rerunTool], outside the generation loop. Mirrors the components handleMessageComplete's
     * inline tool assembly uses (local tools, workspace tools, skill tools, namespaced MCP
     * tools) rather than duplicating that list literal. Unlike that inline assembly, an
     * MCP server with an invalid name is simply skipped here (no addError/abort - a rerun
     * targeting such a tool just reports "not available" like any other missing tool, since
     * this path never sends tool schemas to a model).
     */
/** Shared with ChatService's generation path (moved from ChatService.kt). */
private fun isMcpServerNameValid(name: String): Boolean =
    name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

    /**
     * The single conversation tool-list assembly shared by the generation
     * path (ChatService.handleMessageComplete) and the rerun path. Web-search tools stay
     * per-site via [enableWebSearchTools]; MCP name validation is per-site via
     * [validateMcpNames] (generation validates+drops invalid servers; rerun adds them raw
     * today - preserved until the follow-up decision). A turn someone other than the owner started
     * gets only his safe list ([forTurn]).
     */
    internal suspend fun buildConversationTools(
        assistant: Assistant,
        conversationId: Uuid,
        conversation: Conversation,
        model: Model,
        settings: Settings,
        enableWebSearchTools: Boolean,
        validateMcpNames: Boolean = true,
    ): List<Tool> = forTurn(conversationId, helperShell(conversationId, keepUnattendedRunnable(conversationId, me.rerere.rikkahub.subagent.SubAgentToolScopes.filter(conversationId, buildList {
        val invocationCtx = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
            callerAssistantId = assistant.id.toString(),
            callerConversationId = conversationId.toString(),
            isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
            modelCanSeeImages = Modality.IMAGE in model.inputModalities,
            isEphemeral = conversation.isEphemeral,
            isOwnerChannel = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isOwnerChannel(conversationId),
            pinnedCalls = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.pinnedCalls(conversationId),
            othersTurn = me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId),
        )
        if (enableWebSearchTools) {
            // Research upgrade R3.1 - interactive searches read the top pages; unattended runs
            // stay caption-only, and the "Web fetch and extract" switch turns reading off.
            val pageReader = if (settings.enableWebFetchTools && !invocationCtx.isHeadless) searchPageReader else null
            addAll(createSearchTools(settings, pageReader))
        }
        if (enableWebSearchTools) {
            add(deepResearchToolFor(settings, invocationCtx))
            add(researchDigestToolFor(settings, invocationCtx))
            add(researchHistoryToolFor())
        }
        addAll(host.localTools.getTools(assistant.localTools, invocationCtx))
        // The board tools exist inside a room, and in a one-to-one chat while its crew task runs
        // (B7 §2.3: the lead plans and reports on the board there too). Resolved through
        // Koin rather than a constructor parameter: LocalTools/ChatService both already depend on
        // half this graph, and a new edge here is how DI cycles get built. Same lazy-Koin pattern
        // SubAgentEngine documents for its own ChatService lookup.
        if (conversation.roomMode.isRoom || conversation.roomConfig.teamTask?.active == true) {
            // How a member stays quiet (or reacts) without a message: on every turn of a room with
            // company, whatever the turn's cue says, so the member's tool list stays the same from
            // turn to turn and its cached prefix holds.
            val company = me.rerere.rikkahub.room.RoomScheduler.members(
                conversation.roomHostId ?: conversation.assistantId,
                conversation.participants,
            ).size > 1
            if (company) add(me.rerere.rikkahub.room.roomPassTool())
            runCatching {
                val store = org.koin.java.KoinJavaComponent.getKoin()
                    .get<me.rerere.rikkahub.room.RoomTaskStore>()
                // N3 - a chat room gets no board, claims or task tools (their descriptions told every
                // character to check a board before speaking); a work room does, and so does any
                // room while its team task runs. N4: open board items no longer make a room work.
                if (!conversation.roomConfig.carriesWork()) return@runCatching
                // B7: handing a board item to a helper is subagent_dispatch with task_id; no worker
                // seam is wired here any more.
                addAll(
                    me.rerere.rikkahub.room.createRoomTools(
                        store = store,
                        invocation = invocationCtx,
                        memberNames = settings.assistants.associate { it.id.toString() to it.name },
                        team = me.rerere.rikkahub.room.RoomTeamAccess(
                            read = { host.getConversationFlow(conversationId).value.roomConfig.teamTask },
                            update = { transform ->
                                host.updateConversationState(conversationId) { current ->
                                    val task = current.roomConfig.teamTask ?: return@updateConversationState current
                                    current.copy(roomConfig = current.roomConfig.copy(teamTask = transform(task)))
                                }
                            },
                            roster = crewRoster(conversation, settings).map { it.toString() },
                        ),
                        claims = org.koin.java.KoinJavaComponent.getKoin()
                            .get<me.rerere.rikkahub.room.RoomClaimStore>(),
                    ),
                )
            }.onFailure { error ->
                android.util.Log.w("ChatService", "room tools unavailable: ${error.message}", error)
            }
        }
        addAll(
            createWorkspaceToolsIfReady(assistant.workspaceId?.toString(), conversation.workspaceCwd) {
                // Wave 1, B6: /upload shows only this conversation's attachments.
                me.rerere.rikkahub.data.ai.tools.conversationUploads(
                    host.getConversationFlow(conversationId).value.currentMessages,
                    java.io.File(host.context.filesDir, me.rerere.rikkahub.data.files.FileFolders.UPLOAD),
                )
            },
        )
        if (assistant.enabledSkills.isNotEmpty()) {
            // A character with its own persona in a room with others gets agent-core listed, not
            // inlined; the main agent with no persona of its own keeps it.
            val sharedRoom = conversation.roomMode.isRoom &&
                me.rerere.rikkahub.room.RoomScheduler.members(
                    conversation.roomHostId ?: conversation.assistantId,
                    conversation.participants,
                ).size > 1
            addAll(
                createSkillTools(
                    enabledSkills = assistant.enabledSkills,
                    allSkills = host.skillManager.listSkills(),
                    skillManager = host.skillManager,
                    inlineAutoLoad = me.rerere.rikkahub.data.ai.tools.inlinesAutoLoadSkills(assistant, sharedRoom),
                )
            )
        }
        // The "Reference Recent Chats" feature's tools were orphaned when
        // a dead-code pass removed ChatToolFactory (their last caller): the
        // setting promised "search past conversations" while the model could only see
        // the <=10 static titles. Restored on the LIVE assembly path (shared by the
        // generation and rerun paths); conversation_search inherits the incognito
        // exclusion from the C06 search-layer filters, recent_chats filters in-tool.
        if (assistant.enableRecentChatsReference) {
            addAll(
                me.rerere.rikkahub.data.ai.tools.createConversationTools(
                    conversationRepo = host.conversationRepo,
                    assistantId = assistant.id,
                )
            )
        }
        val allMcp = host.mcpManager.getAllAvailableTools(assistant.id)
        val invalidNames = allMcp.map { it.second }.distinct().filter { !isMcpServerNameValid(it) }
        if (validateMcpNames && invalidNames.isNotEmpty()) {
            host.addError(
                error = IllegalStateException(
                    host.context.getString(
                        R.string.error_mcp_invalid_server_name,
                        invalidNames.joinToString(", ")
                    )
                ),
                conversationId = conversationId,
            )
        }
        allMcp
            .filter { (_, serverName, _) -> !validateMcpNames || isMcpServerNameValid(serverName) }
            .forEach { (serverId, serverName, mcpTool) ->
                val mcpToolName = me.rerere.rikkahub.data.ai.mcp.buildMcpToolName(serverId, serverName, mcpTool.name)
                // Off-spec names (dots, spaces, unicode, overlong
                // composites) 400 EVERY request that carries the tool; drop + log instead
                // of registering a poisoned name. The control listing marks the same set.
                if (!me.rerere.rikkahub.data.ai.mcp.isValidDispatchableToolName(mcpToolName)) {
                    Log.w(
                        TAG,
                        "dropping MCP tool '${mcpTool.name}' of '$serverName': dispatchable name '$mcpToolName' is off-spec",
                    )
                    return@forEach
                }
                add(
                    Tool(
                        name = mcpToolName,
                        description = mcpTool.description ?: "",
                        parameters = { mcpTool.inputSchema },
                        needsApproval = {
                            // A per-server readOnly
                            // declaration suppresses the per-call prompt for that server,
                            // except for hardline names and names that delete, send or post,
                            // judged by the server's own name for the tool.
                            val alwaysAsk = me.rerere.rikkahub.data.ai.tools
                                .ToolApprovalDefaults.requiresApproval(mcpToolName)
                            me.rerere.rikkahub.data.ai.mcp.mcpToolRequiresApproval(
                                alwaysAsk = alwaysAsk,
                                toolNeedsApproval = mcpTool.needsApproval,
                                serverReadOnly = me.rerere.rikkahub.data.ai.mcp.isMcpServerReadOnly(
                                    servers = settings.mcpServers,
                                    serverId = serverId,
                                ),
                                allowsAlwaysAllow = me.rerere.rikkahub.data.ai.mcp.mcpReadOnlyWaivable(mcpTool.name),
                            )
                        },
                        execute = {
                            host.mcpManager.callTool(
                                serverId = serverId,
                                toolName = mcpTool.name,
                                args = it.jsonObject,
                                context = me.rerere.rikkahub.data.ai.mcp.McpCallContext(
                                    conversationId = conversationId.toString(),
                                    assistantId = assistant.id.toString(),
                                ),
                            )
                        },
                    )
                )
            }
    }))))

    /** The workspace tools of [workspaceId] once its shell is READY (moved from ChatService, B9). */
    private suspend fun createWorkspaceToolsIfReady(
        workspaceId: String?,
        cwd: String? = null,
        uploads: () -> List<java.io.File> = { emptyList() },
    ): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = host.workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != me.rerere.workspace.WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, host.workspaceRepository, cwd, uploads)
    }

    /**
     * Who a crew task's plan may assign: a room's members; in a one-to-one chat (B7 §2.3), the lead
     * and its working seats' crew members, the roster the task itself runs with.
     */
    private fun crewRoster(conversation: Conversation, settings: Settings): List<Uuid> {
        val host = conversation.roomHostId ?: conversation.assistantId
        if (conversation.roomMode.isRoom) return me.rerere.rikkahub.room.RoomScheduler.members(host, conversation.participants)
        val lead = settings.assistants.firstOrNull { it.id == host } ?: return listOf(host)
        return me.rerere.rikkahub.subagent.CrewSeats.roster(lead, settings.assistants)
    }

    /**
     * RT-T: a helper armed with its dispatching chat's grants gets termux_run_command guarded by
     * [me.rerere.rikkahub.subagent.HelperShell] (only commands those grants cover run; anything else
     * answers the refusal line) and no other Termux tool. Every other chat: unchanged.
     */
    private suspend fun helperShell(conversationId: Uuid, tools: List<Tool>): List<Tool> {
        val parent = me.rerere.rikkahub.subagent.HelperShell.shellFrom(conversationId) ?: return tools
        return me.rerere.rikkahub.subagent.HelperShell.guard(conversationId, tools) { input ->
            val always = me.rerere.rikkahub.utils.cancellableCatching { host.toolApprovalPreferences.hasAlwaysGrant(me.rerere.rikkahub.subagent.HelperShell.TOOL) }
                .onFailure { Log.w(TAG, "always-grant read failed; the helper's command gets no stored grant", it) }
                .getOrDefault(false)
            me.rerere.rikkahub.subagent.HelperShell.covers(
                inputJson = input,
                parent = parent,
                parentMessages = parentMessagesOf(parent),
                childMessages = host.getConversationFlow(conversationId).value.currentMessages,
                alwaysGranted = always,
            )
        }
    }

    /**
     * The dispatching chat as it stands, for a helper's shell: its open session, else the saved
     * chat. An evicted session's flow is an empty placeholder that would hide its outside text, so
     * it is never read; null (nothing runs) when neither can be read (B7 fix round).
     */
    private suspend fun parentMessagesOf(parent: Uuid): List<me.rerere.ai.ui.UIMessage>? {
        host.loadedMessages(parent)?.let { return it }
        return me.rerere.rikkahub.utils.cancellableCatching { host.conversationRepo.getConversationById(parent) }
            .onFailure { Log.w(TAG, "the helper's chat could not be read; its command does not run", it) }
            .getOrNull()
            ?.currentMessages
    }

    /**
     * Someone other than the owner started this turn (McpUrlGuard.isOthersTurn): the model sees only his
     * safe list, so nothing else is offered, found by tool_search or re-run.
     */
    private suspend fun forTurn(conversationId: Uuid, tools: List<Tool>): List<Tool> =
        if (me.rerere.rikkahub.data.ai.mcp.control.isOthersTurn(conversationId)) {
            me.rerere.rikkahub.data.ai.tools.othersSafeTools(tools)
        } else {
            tools
        }
}

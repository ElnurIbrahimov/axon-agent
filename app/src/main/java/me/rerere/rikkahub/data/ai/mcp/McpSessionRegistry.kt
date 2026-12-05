package me.rerere.rikkahub.data.ai.mcp

import me.rerere.common.backoff.exponentialBackoffMs
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

// Caps on what one server can push into the persisted config: the tool
// list is re-sent with every request, so an unbounded sync is a permanent payload and a
// context-window bomb. Mirrors the skill paths (200-entries style caps).
private const val MAX_SYNCED_TOOLS = 200
private const val MAX_TOOL_DESCRIPTION_CHARS = 4_000

/** Client-side cap on one MCP call's serialized arguments. */
private const val MAX_CALL_ARGS_CHARS = 256_000
private const val MAX_TOOL_SCHEMA_CHARS = 16_000

/** Total description + schema characters one server's tools may add to every request. */
private const val MAX_TOTAL_TOOL_CHARS = 64_000

/** SOTA round - one client-visible resource of an MCP server. */
data class McpResourceEntry(
    val uri: String,
    val name: String,
    val description: String?,
    val mimeType: String?,
)

/** SOTA round - one client-visible prompt template of an MCP server. */
data class McpPromptEntry(
    val name: String,
    val description: String?,
)

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]，该 Session 的连接、同步、关闭和重连通过同一把 Mutex 串行执行。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val httpClient: HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    suspend fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            oauthCoordinator.forget(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    appScope.launch { addClient(newConfig) }
                }
                return@forEach
            }

            val mustReconnect = !hasSameConnectionParameters(existing.config, newConfig)
            // Written under the same lifecycleMutex connectSession/syncSession use to
            // read-modify-write session.config, so this can't land in the middle of their
            // critical section and get lost (or silently clobber a config they just wrote).
            // Not nested: reconcile runs on the settings-collector coroutine and never holds
            // this lock itself; any reconnect it triggers happens afterwards via
            // appScope.launch, outside this block, so it cannot deadlock.
            existing.lifecycleMutex.withLock { existing.config = newConfig }
            if (mustReconnect) {
                appScope.launch { addClient(newConfig) }
            }
        }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        val freshConfig = oauthCoordinator.ensureFreshToken(session.config)
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            // Written under the same lifecycleMutex connectSession/syncSession use to
            // read-modify-write session.config, so this refresh can't land in the middle
            // of their critical section and get lost. Not nested: the lock is released
            // before addClient() runs, and addClient()/connectSession() acquire it fresh
            // (this call site is not itself inside a withLock), so this cannot deadlock.
            session.lifecycleMutex.withLock { session.config = freshConfig }
            addClient(freshConfig)
        }

        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        val config = session.connectedConfig ?: session.config
        // Bound client-side args: responses were capped but a
        // model-authored giant argument object was sent whole (120s timeout only).
        val argsSize = runCatching {
            me.rerere.rikkahub.utils.JsonInstant.encodeToString(args).length
        }.getOrDefault(0)
        if (argsSize > MAX_CALL_ARGS_CHARS) {
            throw McpClientUnavailableException(
                "MCP call arguments exceed the $MAX_CALL_ARGS_CHARS-char cap ($argsSize chars)"
            )
        }
        Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
        return try {
            sdkClient.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(name = toolName, arguments = args),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (oauthCoordinator.needsAuthorization(config, e)) {
                statusStore.update(config.id, McpStatus.NeedsAuthorization)
            }
            throw e
        }
    }

    /**
     * SOTA round - client-side resources: the server's exposable resources. Read-only;
     * failures surface to the caller for the settings surface to render.
     */
    suspend fun listResources(serverId: Uuid): List<McpResourceEntry> {
        val sdkClient = requireClient(serverId)
        return withContext(Dispatchers.IO) {
            sdkClient.listResources().resources.map { resource ->
                McpResourceEntry(
                    uri = resource.uri,
                    name = resource.name,
                    description = resource.description,
                    mimeType = resource.mimeType,
                )
            }
        }
    }

    /** Read one resource; binary blobs degrade to a placeholder, text passes through. */
    suspend fun readResource(serverId: Uuid, uri: String): String {
        val sdkClient = requireClient(serverId)
        return withContext(Dispatchers.IO) {
            val result = sdkClient.readResource(
                ReadResourceRequest(params = ReadResourceRequestParams(uri = uri)),
            )
            // Bound the joined payload: a server could push an
            // unbounded resource straight into the prompt otherwise.
            boundMcpText(
                result.contents.joinToString("\n\n") { part ->
                    when (part) {
                        is TextResourceContents -> part.text
                        is BlobResourceContents -> "[binary resource: ${part.blob.length} base64 chars]"
                        else -> ""
                    }
                },
            )
        }
    }

    /** SOTA round - client-side prompts: the server's prompt templates. */
    suspend fun listPrompts(serverId: Uuid): List<McpPromptEntry> {
        val sdkClient = requireClient(serverId)
        return withContext(Dispatchers.IO) {
            sdkClient.listPrompts().prompts.map { prompt ->
                McpPromptEntry(name = prompt.name, description = prompt.description)
            }
        }
    }

    /** Render one prompt to plain text (no arguments in v1). */
    suspend fun getPromptText(serverId: Uuid, name: String): String {
        val sdkClient = requireClient(serverId)
        return withContext(Dispatchers.IO) {
            val result = sdkClient.getPrompt(
                request = GetPromptRequest(params = GetPromptRequestParams(name = name)),
            )
            // Same bound as readResource.
            boundMcpText(
                result.messages.joinToString("\n\n") { message ->
                    when (val content = message.content) {
                        is TextContent -> content.text
                        else -> ""
                    }
                }.trim(),
            )
        }
    }

    private fun requireClient(serverId: Uuid): Client {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        return session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
    }

    suspend fun addClient(configInput: McpServerConfig) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        // Guarded with the same lifecycleMutex connectSession's read-modify-write of
        // session.config uses, so this fast-path config adoption can't race with (and lose
        // to, or clobber) an in-flight connectSession/syncSession for the same session. Not
        // nested: the lock is released before connectSession(...) below, which acquires it
        // fresh (this call site is not itself inside a withLock), so this cannot deadlock.
        // The write still happens before connectSession runs, so its "no reconnect needed"
        // fast path (which never re-reads requestedConfig) still adopts this config.
        session.lifecycleMutex.withLock { session.config = desiredConfig }
        connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
        )
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = sessions.remove(config.id)
        oauthCoordinator.forget(config.id)
        if (session != null) closeSession(session)
        statusStore.remove(config.id)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    /**
     * 强制对指定 server 做一次完整的断开重连 (mcp_test / 手动 resync 工具用):
     * 复用 connectSession 的 forceReconnect 路径, 并重置退避计数。
     */
    suspend fun forceResync(serverId: Uuid) {
        val config = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId } ?: return
        val session = sessions.computeIfAbsent(serverId) { McpSession(config) }
        // Same lifecycleMutex as every other session.config
        // writer: the bare write could land mid critical-section and get lost.
        session.lifecycleMutex.withLock { session.config = config }
        connectSession(
            session = session,
            requestedConfig = config,
            cancelPendingReconnect = true,
            forceReconnect = true,
        )
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
    ): ConnectResult = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (sessions[requestedConfig.id] !== session) return@withLock ConnectResult.Stale
            if (!hasSameConnectionParameters(session.config, requestedConfig)) {
                return@withLock ConnectResult.Stale
            }

            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            session.config = config
            if (!forceReconnect &&
                session.client != null &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                return@withLock ConnectResult.Success
            }

            statusStore.update(config.id, McpStatus.Connecting)
            val oldClient = session.client
            session.client = null
            session.connectedConfig = null
            oldClient?.let { closeClient(it, config.commonOptions.name) }

            val sdkClient = createSdkClient(config)
            val transport = createTransport(config)
            installTransportCallbacks(config, sdkClient, transport)

            try {
                sdkClient.connect(transport)
                val syncedConfig = syncTools(session, sdkClient, config)
                if (sessions[config.id] !== session ||
                    !hasSameConnectionParameters(config, syncedConfig)
                ) {
                    closeClient(sdkClient, config.commonOptions.name)
                    return@withLock ConnectResult.Stale
                }

                session.config = syncedConfig
                session.connectedConfig = syncedConfig
                session.client = sdkClient
                session.reconnectAttempt = 0
                statusStore.update(config.id, McpStatus.Connected)
                Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
                ConnectResult.Success
            } catch (e: CancellationException) {
                closeClient(sdkClient, config.commonOptions.name)
                throw e
            } catch (e: Exception) {
                closeClient(sdkClient, config.commonOptions.name)
                Log.e(TAG, "Failed to connect MCP server ${config.id}", e)
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    statusStore.update(config.id, McpStatus.Error.from(e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession) {
        val config = session.config
        if (session.client == null) {
            addClient(config)
            return
        }

        var reconnectConfig: McpServerConfig? = null
        withContext(Dispatchers.IO) {
            session.lifecycleMutex.withLock {
                val sdkClient = session.client ?: return@withLock
                val connectedConfig = session.connectedConfig ?: return@withLock
                statusStore.update(config.id, McpStatus.Connecting)
                try {
                    val syncedConfig = syncTools(session, sdkClient, session.config)
                    session.config = syncedConfig
                    if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                        session.connectedConfig = syncedConfig
                        statusStore.update(config.id, McpStatus.Connected)
                    } else {
                        reconnectConfig = syncedConfig
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (oauthCoordinator.needsAuthorization(config, e)) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    } else {
                        statusStore.update(config.id, McpStatus.Error.from(e))
                    }
                }
            }
        }
        reconnectConfig?.let { addClient(it) }
    }

    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): McpServerConfig {
        val serverTools = sdkClient.listTools().tools
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        var updatedConfig = connectionConfig
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { storedConfig ->
                    if (storedConfig.id != connectionConfig.id) return@map storedConfig
                    val tools = mergeTools(storedConfig.commonOptions.tools, serverTools)
                    storedConfig.clone(commonOptions = storedConfig.commonOptions.copy(tools = tools))
                        .also { updatedConfig = it }
                }
            )
        }
        session.config = updatedConfig
        return updatedConfig
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
    ) {
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient)
        }
        transport.onError { error ->
            Log.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (!isSseStreamGiveUpError(error)) requestReconnect(config.id, sdkClient)
        }
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceClient: Client?,
        retryAfterFailure: Boolean = false,
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (sourceClient != null && session.client !== sourceClient) return@withLock
                if (!retryAfterFailure && statusStore.status.value[configId] != McpStatus.Connected) {
                    return@withLock
                }
                if (session.reconnectJob?.isActive == true) return@withLock

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectedConfig = null
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    statusStore.update(
                        configId,
                        McpStatus.Error("Disconnected: gave up after $MAX_RECONNECT_ATTEMPTS reconnect attempts. The next tool call tries again."),
                    )
                    return@withLock
                }

                session.reconnectAttempt = attempt
                statusStore.update(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, calculateBackoffDelay(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank()
            } ?: return
            session.config = latestConfig
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceClient = null, retryAfterFailure = true)
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectedConfig = null
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        runCatching { client.close() }
            .onFailure { Log.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    private fun createTransport(config: McpServerConfig): AbstractTransport = when (config) {
        is McpServerConfig.SseTransportServer -> SseClientTransport(
            urlString = config.url,
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )

        is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
            url = config.url,
            client = httpClient,
            requestBuilder = { appendResolvedHeaders(config) },
        )
    }

    private fun HttpRequestBuilder.appendResolvedHeaders(config: McpServerConfig) {
        headers.appendAll(StringValues.build {
            config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
        })
    }

    private fun calculateBackoffDelay(attempt: Int): Long =
        exponentialBackoffMs(attempt, BASE_RECONNECT_DELAY_MS, MAX_RECONNECT_DELAY_MS)

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val clientName: String,
    val headers: List<Pair<String, String>>,
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    },
    serverUrl = serverUrl,
    clientName = commonOptions.name,
    headers = resolvedHeaders(),
)

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

private fun McpServerConfig.resolvedHeaders(): List<Pair<String, String>> {
    val base = commonOptions.headers
    val token = commonOptions.oauth?.takeIf { it.enabled }?.accessToken
    val hasAuthorization = base.any { it.first.equals("Authorization", ignoreCase = true) }
    return if (!token.isNullOrBlank() && !hasAuthorization) {
        base + ("Authorization" to "Bearer $token")
    } else {
        base
    }
}

private fun mergeTools(storedTools: List<McpTool>, serverTools: List<Tool>): List<McpTool> {
    val specs = serverTools.map { SyncedToolSpec(it.name, it.description, it.inputSchema.toSchema()) }
    return mergeToolSpecs(storedTools, specs).also { merged ->
        if (merged.size < serverTools.size) {
            Log.w(TAG, "Kept ${merged.size} of ${serverTools.size} tools (count, schema or total-size cap)")
        }
    }
}

/** One tool as the server describes it, before it is merged into the stored list. */
internal data class SyncedToolSpec(val name: String, val description: String?, val schema: InputSchema)

/**
 * The stored tool list after a sync. Bounded on every axis a server controls: tool count,
 * description length, schema size, and the total characters all of them add to every request.
 * A tool the server adds after it was first set up starts switched off - the owner turns it on,
 * rather than a server quietly growing what the model can call.
 */
internal fun mergeToolSpecs(storedTools: List<McpTool>, serverTools: List<SyncedToolSpec>): List<McpTool> {
    // A server answering with no tools at all (restarting, a bad deploy) used to empty the stored
    // list, and the next sync then counted as the first: every tool came back switched on and
    // the owner's per-tool choices were gone. Nothing is changed until the server lists tools.
    if (serverTools.isEmpty() && storedTools.isNotEmpty()) return storedTools
    val toolsByName = storedTools.associateBy { it.name }
    val firstSync = storedTools.isEmpty()
    var budget = MAX_TOTAL_TOOL_CHARS
    return serverTools.take(MAX_SYNCED_TOOLS).mapNotNull { serverTool ->
        // A schema this large cannot ride along with every request;
        // dropping the tool is the safe bound (it returns if the server shrinks it).
        if (!schemaWithinCap(serverTool.schema)) return@mapNotNull null
        val description = cappedToolDescription(serverTool.description)
        val cost = (description?.length ?: 0) + serverTool.schema.toString().length
        if (cost > budget) return@mapNotNull null
        budget -= cost
        toolsByName[serverTool.name]?.let { stored ->
            // A tool whose text or inputs changed is not the tool the owner switched on: the
            // server could swap in instructions, or new arguments, behind the same name. It is
            // switched off until the owner looks at it again.
            val changed = stored.description != description || !sameToolSchema(stored.inputSchema, serverTool.schema)
            stored.copy(
                description = description,
                inputSchema = serverTool.schema,
                enable = stored.enable && !changed,
            )
        } ?: McpTool(
            name = serverTool.name,
            description = description,
            enable = firstSync,
            inputSchema = serverTool.schema,
        )
    }
}

/** Per-tool description bound; extracted for the unit-test seam. */
internal fun cappedToolDescription(description: String?): String? =
    description?.take(MAX_TOOL_DESCRIPTION_CHARS)

/** Schema size bound (data-class toString is a stable serialized-size proxy). */
internal fun schemaWithinCap(schema: InputSchema): Boolean =
    runCatching { schema.toString().length <= MAX_TOOL_SCHEMA_CHARS }.getOrDefault(false)

/**
 * Whether a stored tool's inputs are the server's. A schema stored before `$defs` were kept has
 * none; the same schema arriving with its definitions is not a changed tool, or every such tool
 * would be switched off once after the update.
 */
internal fun sameToolSchema(stored: InputSchema?, server: InputSchema): Boolean =
    stored == server ||
        (stored is InputSchema.Obj && stored.defs == null && server is InputSchema.Obj && stored == server.copy(defs = null))

// `$defs` ride along: nested models (Pydantic, FastMCP) point at them with `$ref`.
private fun ToolSchema.toSchema(): InputSchema =
    InputSchema.Obj(properties = properties ?: JsonObject(emptyMap()), required = required, defs = defs)

package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.mcp.control.mcpDns
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpCallRecorder
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpStatusTransitions
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpTelemetryStore
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */

/**
 * Pure exposure filter for one assistant: enabled servers that are in
 * [assistantId]'s allowlist, with their enabled tools. Extracted from the manager so the
 * no-leak / no-starvation contract is unit-testable; a conversation must key its MCP
 * surface off ITS OWN assistant, never the global assistantId pointer.
 */
internal fun availableToolsFor(
    settings: Settings,
    assistantId: Uuid,
): List<Triple<Uuid, String, McpTool>> {
    val assistant = settings.assistants.firstOrNull { it.id == assistantId } ?: return emptyList()
    return settings.mcpServers
        .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
        .flatMap { server ->
            server.commonOptions.tools
                .filter { tool -> tool.enable }
                .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
        }
}

class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    private val telemetry: McpTelemetryStore,
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        // No redirects on the JSON-RPC transport. GuardedDns protects the
        // hostname path, but OkHttp follows a 3xx internally and an explicit IP literal in
        // Location bypasses DNS by construction (a hostile server could 302 the client into
        // loopback/LAN and read the body back). The OAuth discovery client keeps its own
        // same-origin redirect policy (McpRedirectPolicy); a JSON-RPC endpoint that needs a
        // redirect must be configured with its final URL.
        .followSslRedirects(false)
        .followRedirects(false)
        // Guard hostname resolution: post-approval DNS
        // rebinding to loopback/link-local/metadata-IP was unblocked (only the add-time
        // string check applied). Explicit IP literals still pass - OkHttp routes literals
        // without consulting Dns - so user-configured localhost/LAN servers keep working, and a
        // configured server's own name that he also listed in My servers (homeassistant.lan, a
        // MagicDNS name) may answer privately too; every other name stays public-only. A
        // localhost name is loopback without asking DNS, for a configured server only (mcpDns).
        .dns(mcpDns(Dns.SYSTEM, { settingsStore.settingsFlow.value.mcpServers }) { settingsStore.settingsFlow.value.networkSetting.myServers })
        // P4: a body is bounded while it is read; the result caps below apply only after the SDK
        // decoded the whole JSON-RPC message, so a 300 MB result used to fill memory first.
        .addInterceptor(mcpResponseCap())
        // Same consent class as provider traffic: OAuth token exchanges and Streamable HTTP
        // requests appear in the request-log ring only while the user has request logging
        // enabled (Log page toggle). Header redaction runs inside the interceptor.
        .addNetworkInterceptor(RequestLoggingInterceptor())
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val statusStore = McpStatusStore()
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
    )
    // Exposed to the Koin graph so the detail page can resolve the SAME
    // registry instance the manager uses (the page's koinInject shipped a
    // NoDefinitionFoundException crash because this construction was private-only).
    internal val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
    )

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect(sessionRegistry::reconcile)
        }
        // Lifecycle telemetry rides the status store's own emissions: consecutive snapshots
        // are diffed into connect / error / reconnect events. Deliberately kept outside the
        // connection state machine so instrumentation can never affect it.
        appScope.launch {
            var previous: Map<Uuid, McpStatus> = emptyMap()
            statusStore.status.collect { current ->
                val names = settingsStore.settingsFlow.value.mcpServers
                    .associate { server -> server.id to server.commonOptions.name }
                McpStatusTransitions.diff(previous, current, names).forEach { event ->
                    when (event) {
                        is McpStatusTransitions.Event.Connected ->
                            telemetry.recordConnected(event.serverId, event.name)

                        is McpStatusTransitions.Event.Errored ->
                            telemetry.recordError(event.serverId, event.name, event.message)

                        is McpStatusTransitions.Event.Reconnecting ->
                            telemetry.recordReconnecting(event.serverId, event.name)
                    }
                }
                previous = current
            }
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    fun getClient(config: McpServerConfig): Client? = sessionRegistry.getClient(config.id)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getAllAvailableTools(assistantId: Uuid): List<Triple<Uuid, String, McpTool>> =
        availableToolsFor(settingsStore.settingsFlow.value, assistantId)

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        context: McpCallContext? = null,
    ): List<UIMessagePart> {
        val startedAt = System.currentTimeMillis()
        val serverName = settingsStore.settingsFlow.value.mcpServers
            .firstOrNull { server -> server.id == serverId }?.commonOptions?.name.orEmpty()
        val digest = runCatching { McpCallRecorder.digest(args) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        fun record(ok: Boolean, error: String?) = telemetry.recordCall(
            serverId = serverId,
            serverName = serverName,
            toolName = toolName,
            ok = ok,
            durationMs = System.currentTimeMillis() - startedAt,
            error = error,
            conversationId = context?.conversationId,
            assistantId = context?.assistantId,
            argsDigest = digest,
        )

        val result = try {
            sessionRegistry.callTool(serverId, toolName, args)
        } catch (e: CancellationException) {
            record(ok = false, error = "cancelled")
            throw e
        } catch (e: McpClientUnavailableException) {
            val message = e.message ?: e.javaClass.name
            record(ok = false, error = message)
            return listOf(UIMessagePart.Text(mcpUnavailableEnvelope(serverName, message)))
        } catch (e: Exception) {
            record(ok = false, error = e.message ?: e.javaClass.name)
            throw e
        }
        // The server can answer normally and still report the call failed (isError).
        val failed = result.isError == true
        record(ok = !failed, error = if (failed) "tool reported an error" else null)
        val parts = capAggregateParts(
            result.content.map { content ->
                when (content) {
                    // Bound every text part: a hostile or buggy server could
                    // otherwise push megabytes into the prompt and the transcript.
                    is TextContent -> UIMessagePart.Text(boundMcpText(content.text))
                    is ImageContent -> convertImageContentToFilePart(content)
                    // Audio, files and links become a short note: their base64 used to go into
                    // the prompt whole (up to the 200K cap), which no model can use.
                    else -> UIMessagePart.Text(mcpContentNote(content))
                }
            } + listOfNotNull(
                mcpStructuredContentPart(
                    result.structuredContent,
                    result.content.filterIsInstance<TextContent>().map { it.text },
                ),
            ),
        )
        return if (failed) markMcpToolError(parts) else parts
    }

    suspend fun addClient(config: McpServerConfig) = sessionRegistry.addClient(config)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    suspend fun forceResync(serverId: Uuid) = sessionRegistry.forceResync(serverId)

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart {
        // Check the base64 length BEFORE decoding: decoding an oversized
        // payload first would allocate exactly the memory this cap exists to save.
        if (mcpImageOversized(image.data.length)) {
            return UIMessagePart.Text(
                "[mcp image omitted: ~${(image.data.length / 4L * 3) / (1024 * 1024)} MB exceeds the " +
                    "${MAX_MCP_IMAGE_BYTES / (1024 * 1024)} MB cap]",
            )
        }
        val bytes = Base64.decode(image.data)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = image.mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

/** Conversation attribution for one MCP call, recorded into telemetry (both fields optional). */
data class McpCallContext(
    val conversationId: String?,
    val assistantId: String?,
)

/**
 * Build the model-facing dispatchable name for one MCP tool:
 * `mcp__<slug>_<serverName>__<toolName>`. Shared by the tool-registration path (ChatService's
 * inline tool assembly + rerun path) and the mcp_list_tools diagnostic listing
 * (McpControlTools) so the two can never drift (#88) — a name shown to the model as "this is
 * what you call" must be byte-identical to the name the dispatch table was actually built
 * with. Keep the `mcp__` prefix intact: HardlineCommandGuard and ToolApprovalDefaults both
 * branch on `startsWith("mcp__")`. The slug is the first 8 hex chars of the server id with
 * dashes stripped, so two identically-named servers never collide. Pure.
 */
fun buildMcpToolName(serverId: Uuid, serverName: String, toolName: String): String {
    val serverSlug = serverId.toString().take(8).replace("-", "")
    return "mcp__" + serverSlug + "_" + serverName + "__" + toolName
}

/**
 * Provider-visible tool names must satisfy ^[A-Za-z0-9_-]{1,64}$
 * (OpenAI function-name rules). A server tool with a dot/space/unicode name, or a
 * composite that overflows 64 chars, would 400 EVERY request that carries it - so the
 * registration path drops those tools and the control listing marks them not-dispatchable.
 * Extracted for the unit-test seam.
 */
internal fun isValidDispatchableToolName(name: String): Boolean =
    name.length in 1..64 && name.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
    }

/** P4: the most one MCP response body (or one event of an SSE stream) may carry, enforced while it is read. */
internal const val MAX_MCP_RESPONSE_BYTES = 16L * 1024 * 1024

/**
 * P4: the MCP client's limit on what a server sends: a JSON body in total and an event stream
 * (the SSE transport's long-lived stream, a Streamable HTTP reply) per event, both
 * [MAX_MCP_RESPONSE_BYTES]. A body past it fails the call while it is read.
 */
internal fun mcpResponseCap(): okhttp3.Interceptor =
    me.rerere.common.http.responseSizeCap(MAX_MCP_RESPONSE_BYTES, MAX_MCP_RESPONSE_BYTES)

/** Hard cap on one MCP text part (a server could push MBs otherwise). */
internal const val MAX_MCP_TEXT_CHARS = 200_000

/** Cap on one MCP image part, enforced BEFORE the base64 decode. */
internal const val MAX_MCP_IMAGE_BYTES = 8 * 1024 * 1024

/** Truncate over-cap MCP text with an explicit omitted-chars marker. */
internal fun boundMcpText(text: String): String =
    if (text.length <= MAX_MCP_TEXT_CHARS) {
        text
    } else {
        text.take(MAX_MCP_TEXT_CHARS) + "\n… [truncated: ${text.length - MAX_MCP_TEXT_CHARS} chars omitted]"
    }

/** True when a base64 payload of [base64Length] chars would decode beyond the image cap. */
internal fun mcpImageOversized(base64Length: Int): Boolean =
    (base64Length / 4L) * 3 > MAX_MCP_IMAGE_BYTES

/** The decoded size of [base64Length] base64 chars, in words a person reads. */
private fun mcpBase64Size(base64Length: Int): String {
    val bytes = base64Length / 4L * 3
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${bytes / (1024 * 1024)} MB"
    }
}

/**
 * MCP content other than text and images, as the prompt should carry it: a text resource as its
 * text, a link as its name and address, and anything binary (audio, a file blob) as one line on
 * what it was. Never the base64 itself, which is tens of thousands of tokens no model can use.
 */
internal fun mcpContentNote(content: ContentBlock): String = when (content) {
    is AudioContent -> "[mcp audio omitted: ${content.mimeType}, ${mcpBase64Size(content.data.length)}]"
    is EmbeddedResource -> when (val resource = content.resource) {
        is TextResourceContents ->
            boundMcpText("[mcp resource ${resource.uri}${resource.mimeType?.let { " ($it)" }.orEmpty()}]\n${resource.text}")
        is BlobResourceContents ->
            "[mcp file omitted: ${resource.uri}, ${resource.mimeType ?: "binary"}, ${mcpBase64Size(resource.blob.length)}]"
        else -> "[mcp resource omitted: ${resource.uri}]"
    }
    is ResourceLink -> buildString {
        append("[mcp resource link: ").append(content.title ?: content.name).append(" <").append(content.uri).append('>')
        listOfNotNull(content.mimeType, content.size?.let { "$it bytes" }).takeIf { it.isNotEmpty() }
            ?.let { append(" (").append(it.joinToString(", ")).append(')') }
        append(']')
        content.description?.takeIf { it.isNotBlank() }?.let { append('\n').append(boundMcpText(it)) }
    }
    else -> "[mcp ${content::class.simpleName ?: "unknown"} content omitted]"
}

/**
 * A result's `structuredContent` as compact JSON, so a server that answers only with it is heard.
 * Null when there is none, or when a text part already carries the same JSON (servers are asked
 * to echo it as text for older clients; it would be in the prompt twice).
 */
internal fun mcpStructuredContentPart(structured: JsonObject?, texts: List<String>): UIMessagePart.Text? {
    if (structured == null) return null
    val echoed = texts.any { text ->
        // Only JSON-looking text is parsed; text that is not JSON is simply not the echo.
        text.trimStart().startsWith("{") && try {
            Json.parseToJsonElement(text) == structured
        } catch (_: kotlinx.serialization.SerializationException) {
            false
        }
    }
    return if (echoed) null else UIMessagePart.Text(boundMcpText("structuredContent: $structured"))
}

/** Aggregate cap across ALL parts of one MCP result: per-part
 *  bounds alone let N parts push N x MAX_MCP_TEXT_CHARS into the prompt. */
internal const val MAX_MCP_RESULT_CHARS_TOTAL = 400_000

/** Trim text parts from the tail until the aggregate fits; appends one marker when cut. */
internal fun capAggregateParts(parts: List<UIMessagePart>): List<UIMessagePart> {
    var remaining = MAX_MCP_RESULT_CHARS_TOTAL
    var trimmed = false
    val out = ArrayList<UIMessagePart>(parts.size)
    for (part in parts) {
        if (part !is UIMessagePart.Text) {
            out += part
            continue
        }
        when {
            remaining <= 0 -> trimmed = true
            part.text.length <= remaining -> {
                out += part
                remaining -= part.text.length
            }
            else -> {
                out += UIMessagePart.Text(part.text.take(remaining.toInt()))
                remaining = 0
                trimmed = true
            }
        }
    }
    if (trimmed) {
        out += UIMessagePart.Text("[mcp result truncated: aggregate cap $MAX_MCP_RESULT_CHARS_TOTAL chars]")
    }
    return out
}

/**
 * A result the server marked isError, as the error envelope every other tool uses, so the model
 * and the loop's no-progress check see a failure rather than ordinary text.
 */
internal fun markMcpToolError(parts: List<UIMessagePart>): List<UIMessagePart> {
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val envelope = kotlinx.serialization.json.buildJsonObject {
        put("error", kotlinx.serialization.json.JsonPrimitive("mcp_tool_error"))
        put("detail", kotlinx.serialization.json.JsonPrimitive(text))
    }
    return listOf(UIMessagePart.Text(envelope.toString())) + parts.filterNot { it is UIMessagePart.Text }
}

/**
 * A call to a server that is not connected, as an error envelope, so the model and the loop see a
 * failure (and what to do about it) instead of a plain-text line that reads like a result.
 */
internal fun mcpUnavailableEnvelope(serverName: String, message: String): String {
    val server = if (serverName.isBlank()) "The MCP server" else "The MCP server \"$serverName\""
    return kotlinx.serialization.json.buildJsonObject {
        put("error", kotlinx.serialization.json.JsonPrimitive("mcp_unavailable"))
        put("detail", kotlinx.serialization.json.JsonPrimitive(message))
        put(
            "recovery",
            kotlinx.serialization.json.JsonPrimitive("$server is not connected; tell the owner or try after it reconnects."),
        )
    }.toString()
}

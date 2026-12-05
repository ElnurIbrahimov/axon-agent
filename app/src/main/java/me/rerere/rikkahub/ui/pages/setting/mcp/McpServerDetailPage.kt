package me.rerere.rikkahub.ui.pages.setting.mcp

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import me.rerere.rikkahub.data.ai.mcp.McpPromptEntry
import me.rerere.rikkahub.data.ai.mcp.McpResourceEntry
import me.rerere.rikkahub.data.ai.mcp.McpSessionRegistry
import org.koin.compose.koinInject
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CancelCircle
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpCallRecord
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpServerStats
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpToolStats
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.writeClipboardText
import org.koin.androidx.compose.koinViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog

/**
 * MCP server detail: live status, connection health counters, per-tool usage, and the recent
 * call audit trail. Read-mostly; actions are Resync and Clear telemetry.
 */
@Composable
fun McpServerDetailPage(
    serverId: Uuid,
    vm: McpTelemetryVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showClearConfirm by remember { mutableStateOf(false) }
    var failuresOnly by remember { mutableStateOf(false) }
    var expandedIndex by remember { mutableStateOf(-1) }

    // SOTA round - client-side resources + prompts, fetched on connect.
    val registry = koinInject<McpSessionRegistry>()
    val clipboard = LocalClipboardManager.current
    var resources by remember { mutableStateOf<List<McpResourceEntry>?>(null) }
    var prompts by remember { mutableStateOf<List<McpPromptEntry>?>(null) }
    var detail by remember { mutableStateOf<Pair<String, String>?>(null) }

    val server = remember(settings, serverId) {
        settings.mcpServers.firstOrNull { it.id == serverId }
    }

    if (server == null) {
        AppPage(title = "MCP") { padding ->
            Text(
                text = stringResource(R.string.setting_mcp_detail_server_missing),
                modifier = Modifier.padding(padding).padding(vertical = 16.dp),
            )
        }
        return
    }

    val status by androidx.compose.runtime.remember(vm, server.id) { vm.statusOf(server) }.collectAsStateWithLifecycle(McpStatus.Idle)
    LaunchedEffect(serverId, status) {
        if (status is McpStatus.Connected) {
            resources = runCatching { registry.listResources(serverId) }.getOrDefault(emptyList())
            prompts = runCatching { registry.listPrompts(serverId) }.getOrDefault(emptyList())
        } else {
            resources = null
            prompts = null
        }
    }
    val stats = telemetry.servers[serverId.toString()]
    val tools = telemetry.tools.values
        .filter { it.serverId == serverId.toString() }
        .sortedByDescending { it.callCount }
    val calls = telemetry.recentCalls
        .filter { it.serverId == serverId.toString() }
        .let { if (failuresOnly) it.filter { record -> !record.ok } else it }

    AppConfirmDialog(
        show = showClearConfirm,
        title = stringResource(R.string.setting_mcp_detail_clear),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            vm.clearTelemetry()
            showClearConfirm = false
        },
        onDismiss = { showClearConfirm = false },
        destructive = true,
    ) {
        Text(stringResource(R.string.setting_mcp_detail_clear_confirm))
    }

    // SOTA round - resource / prompt detail: scrollable text + copy.
    detail?.let { (title, text) ->
        AlertDialog(
            onDismissRequest = { detail = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(title, maxLines = 1) },
            text = {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                AppPrimaryButton(onClick = { clipboard.setText(AnnotatedString(text)) }) {
                    Text(stringResource(R.string.setting_mcp_detail_copy))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { detail = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    AppPage(title = server.commonOptions.name.ifBlank { "MCP" }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                StatusCard(name = server.commonOptions.name, status = status, stats = stats)
            }
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppSecondaryButton(
                        onClick = { scope.launch { vm.resync(serverId) } },
                    ) {
                        Icon(HugeIcons.Refresh01, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.setting_mcp_detail_resync))
                    }
                    AppSecondaryButton(onClick = { showClearConfirm = true }) {
                        Text(stringResource(R.string.setting_mcp_detail_clear))
                    }
                }
            }
            item {
                Text(
                    text = stringResource(R.string.setting_mcp_detail_tools_header),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (tools.isEmpty()) {
                item { EmptyHint(stringResource(R.string.setting_mcp_detail_no_tools)) }
            } else {
                itemsIndexed(tools, key = { _, tool -> tool.toolName }) { _, tool ->
                    ToolStatsRow(tool)
                }
            }
            // SOTA round - resources: read-only server content the user can inspect/copy.
            resources?.let { entries ->
                item {
                    Text(
                        text = stringResource(R.string.setting_mcp_detail_resources_header),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (entries.isEmpty()) {
                    item { EmptyHint(stringResource(R.string.setting_mcp_detail_no_resources)) }
                } else {
                    itemsIndexed(entries, key = { _, entry -> "res-${entry.uri}" }) { _, entry ->
                        AppCard(
                            onClick = {
                                scope.launch {
                                    val text = runCatching { registry.readResource(serverId, entry.uri) }
                                        .getOrElse { e -> e.message ?: "read failed" }
                                    detail = entry.name.ifBlank { entry.uri } to text
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = entry.name.ifBlank { entry.uri },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                )
                                entry.description?.takeIf { it.isNotBlank() }?.let { description ->
                                    Text(
                                        text = description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // SOTA round - prompts: render to text and copy.
            prompts?.let { entries ->
                item {
                    Text(
                        text = stringResource(R.string.setting_mcp_detail_prompts_header),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (entries.isEmpty()) {
                    item { EmptyHint(stringResource(R.string.setting_mcp_detail_no_prompts)) }
                } else {
                    itemsIndexed(entries, key = { _, entry -> "prompt-${entry.name}" }) { _, entry ->
                        AppCard(
                            onClick = {
                                scope.launch {
                                    val text = runCatching { registry.getPromptText(serverId, entry.name) }
                                        .getOrElse { e -> e.message ?: "prompt failed" }
                                    detail = entry.name to text
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                )
                                entry.description?.takeIf { it.isNotBlank() }?.let { description ->
                                    Text(
                                        text = description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.setting_mcp_detail_recent_calls),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row {
                        AppFilterChip(
                            selected = !failuresOnly,
                            onClick = { failuresOnly = false },
                            label = { Text(stringResource(R.string.setting_mcp_detail_filter_all)) },
                        )
                        Spacer(Modifier.width(8.dp))
                        AppFilterChip(
                            selected = failuresOnly,
                            onClick = { failuresOnly = true },
                            label = { Text(stringResource(R.string.setting_mcp_detail_filter_failures)) },
                        )
                    }
                }
            }
            if (calls.isEmpty()) {
                item { EmptyHint(stringResource(R.string.setting_mcp_detail_no_calls)) }
            } else {
                itemsIndexed(calls, key = { index, record -> "$index-${record.ts}-${record.toolName}" }) { index, record ->
                    CallRecordRow(
                        record = record,
                        expanded = expandedIndex == index,
                        onToggle = { expandedIndex = if (expandedIndex == index) -1 else index },
                        onOpenConversation = record.conversationId?.let { id ->
                            { navController.navigate(Screen.Chat(id = id)) }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCard(name: String, status: McpStatus, stats: McpServerStats?) {
    AppCard {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (status) {
                    McpStatus.Idle -> Text(stringResource(R.string.setting_mcp_detail_status_idle), style = MaterialTheme.typography.titleMedium)
                    McpStatus.Connecting -> {
                        LoadingIndicator(Modifier.size(18.dp))
                        Text(stringResource(R.string.setting_mcp_detail_status_connecting), style = MaterialTheme.typography.titleMedium)
                    }
                    McpStatus.Connected -> {
                        Icon(HugeIcons.CheckmarkCircle02, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.setting_mcp_detail_status_connected), style = MaterialTheme.typography.titleMedium)
                    }
                    is McpStatus.Reconnecting -> {
                        LoadingIndicator(Modifier.size(18.dp))
                        // Was a hardcoded English literal.
                        Text(
                            stringResource(R.string.mcp_status_reconnecting, status.attempt, status.maxAttempts),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    is McpStatus.Error -> {
                        Icon(HugeIcons.CancelCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.setting_mcp_detail_status_error), style = MaterialTheme.typography.titleMedium)
                    }
                    McpStatus.NeedsAuthorization -> Text(stringResource(R.string.setting_mcp_detail_status_needs_auth), style = MaterialTheme.typography.titleMedium)
                    McpStatus.Authorizing -> Text(stringResource(R.string.setting_mcp_detail_status_authorizing), style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.weight(1f))
                Text(name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            val lastError = stats?.lastErrorMessage
            if (status is McpStatus.Error) {
                val error = status as McpStatus.Error
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (lastError != null) {
                Text(
                    text = stringResource(R.string.setting_mcp_detail_last_error) + ": " + lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                StatCell(stringResource(R.string.setting_mcp_detail_uptime), stats?.successRatio?.let { "${(it * 100).toInt()}%" } ?: "\u2014")
                StatCell(stringResource(R.string.setting_mcp_detail_latency_p50), stats?.p50LatencyMs?.let { "$it ms" } ?: "\u2014")
                StatCell(stringResource(R.string.setting_mcp_detail_calls_today), (stats?.callsToday ?: 0).toString())
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                StatCell(stringResource(R.string.setting_mcp_detail_connects), (stats?.connectCount ?: 0).toString())
                StatCell(stringResource(R.string.setting_mcp_detail_errors), (stats?.errorCount ?: 0).toString())
                StatCell(stringResource(R.string.setting_mcp_detail_reconnects), (stats?.reconnectCount ?: 0).toString())
                StatCell(stringResource(R.string.setting_mcp_detail_calls), (stats?.callCount ?: 0).toString())
                StatCell(stringResource(R.string.setting_mcp_detail_failures), (stats?.failCount ?: 0).toString())
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToolStatsRow(tool: McpToolStats) {
    AppCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(tool.toolName, style = MaterialTheme.typography.titleSmall, fontFamily = FontFamily.Monospace)
            Text(
                text = stringResource(
                    R.string.setting_mcp_detail_tool_line,
                    tool.callCount,
                    tool.failCount,
                    tool.avgMs,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            tool.lastCallAt?.let { ts ->
                Text(
                    text = stringResource(R.string.setting_mcp_detail_last_call) + ": " + fmtTs(ts),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CallRecordRow(
    record: McpCallRecord,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenConversation: (() -> Unit)?,
) {
    val context = LocalContext.current
    AppCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (record.ok) HugeIcons.CheckmarkCircle02 else HugeIcons.CancelCircle,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (record.ok) MaterialTheme.appSurfaces.success else MaterialTheme.colorScheme.error,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.toolName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = fmtTs(record.ts) + "  \u00b7  " + record.durationMs + " ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (onOpenConversation != null) {
                    IconButton(onClick = onOpenConversation) {
                        Icon(HugeIcons.Link01, stringResource(R.string.setting_mcp_detail_open_conversation), Modifier.size(18.dp))
                    }
                }
                IconButton(onClick = {
                    context.writeClipboardText(buildString {
                        append(record.serverName.ifBlank { record.serverId })
                        append(" / ")
                        append(record.toolName)
                        append(if (record.ok) " ok " else " failed ")
                        append(record.durationMs)
                        append("ms")
                        record.error?.let { append(" | error: ").append(it) }
                        record.argsDigest?.let { append(" | args: ").append(it) }
                    })
                }) {
                    Icon(HugeIcons.Copy01, stringResource(R.string.copy), Modifier.size(18.dp))
                }
            }
            if (!record.ok && record.error != null) {
                Text(
                    text = record.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (record.argsDigest != null) {
                AppQuietButton(onClick = onToggle, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)) {
                    Text(
                        text = stringResource(R.string.setting_mcp_detail_args),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (expanded) {
                    Text(
                        text = record.argsDigest,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

private val TS_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

private fun fmtTs(ts: Long): String =
    Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(TS_FORMAT)

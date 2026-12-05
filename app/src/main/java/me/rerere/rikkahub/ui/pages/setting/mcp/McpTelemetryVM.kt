package me.rerere.rikkahub.ui.pages.setting.mcp

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpTelemetry
import me.rerere.rikkahub.data.ai.mcp.telemetry.McpTelemetryStore
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid

/** Backs the MCP server detail screen: telemetry snapshot, live status, and actions. */
class McpTelemetryVM(
    private val telemetryStore: McpTelemetryStore,
    private val mcpManager: McpManager,
    settingsStore: SettingsStore,
) : ViewModel() {
    val telemetry: StateFlow<McpTelemetry> = telemetryStore.state
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    fun statusOf(config: McpServerConfig): Flow<McpStatus> = mcpManager.getStatus(config)

    suspend fun resync(serverId: Uuid) = mcpManager.forceResync(serverId)

    fun clearTelemetry() = telemetryStore.clear()
}

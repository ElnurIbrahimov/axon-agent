package me.rerere.rikkahub.service

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.ai.tools.local.AgentPause
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * State-aware Stop tile: active while any conversation is generating or a workflow run is
 * working; a tap lifts a pause, aborts every running workflow and ends every running turn (the
 * same stop path as the in-app button, the pill's Stop and the notification action, including the
 * live-update chip cleanup). Safe while locked - it stops work instead of exposing anything.
 */
class StopAgentTileService : TileService(), KoinComponent {

    private val chatService: ChatService by inject()
    private val workflowEngine: WorkflowEngine by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartListening() {
        super.onStartListening()
        refreshState()
    }

    override fun onClick() {
        super.onClick()
        // Before a staged restore or the pre-update copy has finished nothing can be running, and
        // reaching the chat service would open the database on the main thread and wait for it.
        if (!bootRestoreGate.isCompleted) return
        scope.launch {
            // A paused screen step would otherwise sit waiting on Resume after the stop.
            AgentPause.resume()
            workflowEngine.activeRuns.value.filterValues { it.status == "running" }.keys
                .forEach(workflowEngine::requestAbort)
            val generating = chatService.generatingConversationIds()
            generating.forEach { id ->
                runCatching { chatService.stopGeneration(id) }
            }
            refreshState()
        }
    }

    private fun refreshState() {
        val tile = qsTile ?: return
        // Same reason as in onClick: the tile keeps its last state until the gate opens.
        if (!bootRestoreGate.isCompleted) return
        val runs = workflowEngine.activeRuns.value.values.map { it.status }
        val busy = stopTileBusy(chatService.generatingConversationIds().size, runs)
        tile.state = if (busy) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (busy) {
                getString(me.rerere.rikkahub.R.string.qs_tile_stop_running)
            } else {
                getString(me.rerere.rikkahub.R.string.qs_tile_stop_idle)
            }
        }
        tile.updateTile()
    }
}

/** The tile is lit while a chat turn generates or a workflow run is still running. */
internal fun stopTileBusy(chats: Int, runs: Collection<String>) = chats > 0 || runs.any { it == "running" }

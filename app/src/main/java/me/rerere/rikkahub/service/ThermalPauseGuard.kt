package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomModels
import me.rerere.rikkahub.room.RoomScheduler
import kotlin.uuid.Uuid
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Thermal pause for local inference.
 *
 * A hot device throttles the CPU/GPU mid-inference, which turns a normal turn into minutes of
 * wall time and can abort native model execution. [ChatGenerationForegroundService] watches
 * the platform thermal status while a generation is running and calls this guard on SEVERE;
 * every conversation with an active job is stopped cleanly (the turn is stamped cancelled by
 * the normal stop path), so the user gets a clear "stopped" state instead of a device that
 * cooks itself and a garbage partial reply.
 */
internal object ThermalPauseGuard : KoinComponent {

    private const val TAG = "ThermalPauseGuard"

    /** How long to wait for the active-job snapshot before giving up (never blocks a service). */
    private const val JOB_SNAPSHOT_TIMEOUT_MS = 2_000L

    private val chatService: ChatService by inject()
    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Disarmed after a stop until the device cools below MODERATE (no stop after stop near the line). */
    @Volatile private var armed = true

    /** Every thermal status change, from whichever service is listening. */
    fun onThermalStatus(status: Int) {
        val step = thermalStep(armed, status)
        armed = step.armed
        if (step.stop) {
            Log.w(TAG, "Thermal status $status reached SEVERE: stopping on-device generations")
            pauseInflightGenerations()
        }
    }

    fun pauseInflightGenerations() {
        scope.launch {
            runCatching {
                val jobs = withTimeoutOrNull(JOB_SNAPSHOT_TIMEOUT_MS) {
                    chatService.getConversationJobs().first()
                }.orEmpty()
                val settings = settingsStore.settingsFlowRaw.first()
                // Only on-device models heat the phone: a cloud reply costs it almost nothing and
                // used to be stopped all the same.
                val active = jobs.filterValues { it != null }.keys.filter { id ->
                    runsOnDeviceIn(chatService.peekConversationState(id), settings)
                }
                if (active.isEmpty()) {
                    Log.i(TAG, "Thermal pause requested with no active generation")
                    return@launch
                }
                Log.w(TAG, "Stopping ${active.size} active generation(s) due to device heat")
                active.forEach { conversationId ->
                    runCatching { chatService.stopGeneration(conversationId) }
                        .onFailure { Log.w(TAG, "Thermal stop failed for $conversationId", it) }
                }
            }.onFailure { Log.w(TAG, "Thermal pause failed", it) }
        }
    }
}

/** The guard's next state for a thermal [status]: stop at SEVERE once, re-arm below MODERATE. */
internal data class ThermalStep(val stop: Boolean, val armed: Boolean)

internal fun thermalStep(armed: Boolean, status: Int): ThermalStep = when {
    status >= android.os.PowerManager.THERMAL_STATUS_SEVERE && armed -> ThermalStep(stop = true, armed = false)
    status < android.os.PowerManager.THERMAL_STATUS_MODERATE -> ThermalStep(stop = false, armed = true)
    else -> ThermalStep(stop = false, armed = armed)
}

/**
 * The models a generation in [conv] may run on, resolved as the engine does: a 1:1 chat's own
 * pick, else its assistant's, else the app default; in a room of two or more, each member's room
 * model, else its own, else the default. A room of one runs as a 1:1 chat (ChatService only
 * treats a speaker as a room member when the room has more than one). The chat's own model alone
 * missed an assistant pinned to a local model and every room member.
 */
internal fun thermalModelIds(conv: Conversation?, s: Settings): List<Uuid> {
    if (conv == null) return listOf(s.chatModelId)
    val members = if (conv.roomMode.isRoom) {
        RoomScheduler.members(conv.roomHostId ?: conv.assistantId, conv.participants)
    } else {
        emptyList()
    }
    return if (members.size > 1) {
        members.mapNotNull { RoomModels.resolve(conv.roomConfig, it, s) }
    } else {
        listOf(conv.chatModelId ?: s.getAssistantById(conv.assistantId)?.chatModelId ?: s.chatModelId)
    }
}

/** True when any model [conv] may run on is on the phone itself. */
internal fun runsOnDeviceIn(conv: Conversation?, s: Settings): Boolean =
    thermalModelIds(conv, s).any { id -> s.findModelById(id)?.findProvider(s.providers)?.let(::runsOnDevice) == true }

/** Models that run on the phone itself (and heat it). */
internal fun runsOnDevice(provider: me.rerere.ai.provider.ProviderSetting): Boolean =
    provider is me.rerere.ai.provider.ProviderSetting.AICore ||
        provider is me.rerere.ai.provider.ProviderSetting.LiteRtLocal ||
        provider is me.rerere.ai.provider.ProviderSetting.LlamaCppLocal

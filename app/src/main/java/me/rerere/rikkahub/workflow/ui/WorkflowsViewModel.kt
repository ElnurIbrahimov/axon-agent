package me.rerere.rikkahub.workflow.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.model.WorkflowRun
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import me.rerere.rikkahub.workflow.repository.WorkflowRepository.Loaded

class WorkflowsViewModel(
    private val repository: WorkflowRepository,
    private val engine: WorkflowEngine,
    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
) : ViewModel() {

    val workflows: StateFlow<List<Loaded>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { repository.setEnabled(id, enabled) }
    }

    fun delete(id: String, onDone: () -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteCascading(id)
            onDone()
        }
    }

    suspend fun runNow(id: String): WorkflowEngine.FireOutcome = engine.fire(id, manual = true)

    /** Phase 3 - a run with every side effect stubbed, for the "Test run" timeline. */
    suspend fun dryRun(id: String) = engine.dryRun(id)

    /** SOTA plan 5.1 - live runs for the Operate HUD. */
    val activeRuns: StateFlow<Map<String, WorkflowEngine.LiveRun>> = engine.activeRuns

    /** Ask the running fire for [id] to stop after its current step. */
    fun abort(id: String) = engine.requestAbort(id)

    /** SOTA plan 5.3 - persist a recorded draft; returns its id for navigation. */
    suspend fun saveRecorded(definition: me.rerere.rikkahub.workflow.model.WorkflowDefinition): String {
        repository.upsert(definition)
        return definition.id
    }

    /** Authoring assistant for recorded workflows (engine resolves its tool surface). */
    suspend fun authoringAssistantId(): String? = runCatching {
        settingsStore.settingsFlowRaw.first().getCurrentAssistant().id.toString()
    }.onFailure { android.util.Log.w("WorkflowsVM", "authoring assistant lookup failed", it) }
        .getOrNull()

    suspend fun history(id: String, limit: Int = 20): List<WorkflowRun> =
        repository.lastRuns(id, limit)

    suspend fun get(id: String): Loaded? = repository.getById(id)
}

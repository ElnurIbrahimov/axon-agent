package me.rerere.rikkahub.ui.pages.journal

import android.app.Application
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.ai.memory.DayEpisode
import me.rerere.rikkahub.data.ai.memory.JournalEntry
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.data.ai.memory.RecallCheck
import me.rerere.rikkahub.data.ai.memory.RecallCheckState
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.forge.SkillEvaluator
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.MemoryDreamWorker

/** Phase 4 - backs the Journal page: calls, days, the learning toggle and the recall check. */
class JournalVM(
    private val app: Application,
    private val journal: JournalStore,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    providerManager: ProviderManager,
) : ViewModel() {
    val entries: StateFlow<List<JournalEntry>?> = journal.entries
    val episodes: StateFlow<List<DayEpisode>?> = journal.episodes

    /** Automatic memory: extraction after each turn and the nightly page. */
    val learnEnabled = settingsStore.settingsFlow
        .map { it.memoryExtractionEnabled }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val recallCheck = RecallCheck(
        dir = journal.dir,
        ask = SkillEvaluator.judgeWith(settingsStore, providerManager),
        // The same recall the prompt uses (floor, keyword and graph arms, pinned rows), not
        // the search tool's ranking: the score is meant to say what a turn would see.
        search = { scope, query, limit -> memoryRepository.getMemoriesForInjectionSemantic(scope, query, limit) },
    )
    private val _recall = MutableStateFlow<RecallCheckState?>(null)
    val recall: StateFlow<RecallCheckState?> = _recall.asStateFlow()
    private val _recallRunning = MutableStateFlow(false)
    val recallRunning: StateFlow<Boolean> = _recallRunning.asStateFlow()

    /** Why the last recall check failed (no model, no network); null after a check that ran. */
    private val _recallError = MutableStateFlow<String?>(null)
    val recallError: StateFlow<String?> = _recallError.asStateFlow()

    init {
        viewModelScope.launch {
            journal.load()
            _recall.value = recallCheck.state()
        }
    }

    fun setLearnEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsStore.update { it.copy(memoryExtractionEnabled = enabled) } }
    }

    fun setOutcome(id: String, outcome: String?) = viewModelScope.launch { journal.setOutcome(id, outcome) }

    /** "Not sure yet": ask again in two weeks. */
    fun postpone(id: String) = viewModelScope.launch { journal.postpone(id, LocalDate.now().plusDays(14).toString()) }

    fun delete(id: String) = viewModelScope.launch { journal.deleteEntry(id) }

    fun writeYesterdayNow() = MemoryDreamWorker.enqueueNow(app)

    /** The latest manual page run's result; null while it is still going. */
    val writeResult: StateFlow<me.rerere.rikkahub.service.DreamResult?> =
        androidx.work.WorkManager.getInstance(app)
            .getWorkInfosForUniqueWorkFlow(me.rerere.rikkahub.service.MemoryDreamWorker.WORK_NAME_MANUAL)
            .map { infos ->
                infos.lastOrNull()?.takeIf { it.state.isFinished }?.let { info ->
                    info.outputData.getString(me.rerere.rikkahub.service.MemoryDreamWorker.KEY_RESULT)
                        ?.let { name -> me.rerere.rikkahub.service.DreamResult.entries.firstOrNull { it.name == name } }
                        ?: me.rerere.rikkahub.service.DreamResult.FAILED
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun runRecallCheck() {
        if (_recallRunning.value) return
        _recallRunning.value = true
        _recallError.value = null
        viewModelScope.launch {
            try {
                val assistant = settingsStore.settingsFlow.first().getCurrentAssistant()
                val scope = if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistant.id.toString()
                recallCheck.run(scope, memoryRepository.getMemoriesOfAssistant(scope))
                _recall.value = recallCheck.state()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // It only went to the log: the button came back and nothing said the check had failed.
                Log.w("JournalVM", "recall check failed", e)
                _recallError.value = e.message ?: e::class.simpleName.orEmpty()
            } finally {
                _recallRunning.value = false
            }
        }
    }
}

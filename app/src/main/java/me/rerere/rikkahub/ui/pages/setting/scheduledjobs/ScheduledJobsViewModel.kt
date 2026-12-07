package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.database.SQLException
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.JobEditOutcome
import me.rerere.rikkahub.data.ai.tools.local.saveJobEdit
import me.rerere.rikkahub.data.brief.DailyBriefJob
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.utils.UiState

/**
 * Backs the Settings → Scheduled Jobs list + detail screens. Mirrors the responsibilities
 * the cron-job *tools* expose to the LLM (`list_jobs`, `pause_job`, `resume_job`,
 * `trigger_job_now`, `delete_job`, `get_job_history`) so the UI can drive every operation
 * the assistant can — without going through the LLM.
 *
 * State changes go through [ScheduledJobRepository] AND [CronJobScheduler] in the same
 * order the tools use, so the WorkManager schedule and the DB row stay in lock-step.
 */
/** Upper bound for the daily background-run cap the screen accepts. */
internal const val MAX_HEADLESS_RUNS_PER_DAY = 10_000

class ScheduledJobsViewModel(
    private val repository: ScheduledJobRepository,
    private val runRepository: ScheduledJobRunRepository,
    private val scheduler: CronJobScheduler,
    private val settingsStore: SettingsStore,
) : ViewModel() {

    val jobs: StateFlow<List<ScheduledJobEntity>> =
        repository.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** The start of each job's newest real run by job id, manual runs included (see [lastFiredMs]). */
    val lastFiredAt: StateFlow<Map<String, Long>> = runRepository.observeLastRealRuns()
        .map { rows -> rows.associate { it.jobId to it.startedAtMs } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** The job's row as stored now; Success(null) when no job has [id] (deleted, or an old link). */
    fun observeJob(id: String): Flow<UiState<ScheduledJobEntity?>> =
        repository.observeById(id).map { UiState.Success(it) }

    /** The job's newest runs, newest first; a run appears as it starts and updates as it ends. */
    fun observeHistory(id: String, limit: Int = 20): Flow<List<ScheduledJobRunEntity>> =
        runRepository.observeRecent(id, limit)

    /** Completion-notification preference (default ON when the key has never been written). */
    val notifyOnSuccess: StateFlow<Boolean> = settingsStore.settingsFlow
        .map { it.cronNotifyOnSuccess }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** Global pause state (epoch ms; 0 = running). */
    val automationsPausedUntil: StateFlow<Long> = settingsStore.settingsFlow
        .map { it.automationsPausedUntilMs }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    /** Global daily cap on background runs (scheduled jobs and workflows); 0 = no cap. */
    val headlessMaxRunsPerDay: StateFlow<Int> = settingsStore.settingsFlow
        .map { it.headlessMaxRunsPerDay }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), me.rerere.rikkahub.data.datastore.DEFAULT_HEADLESS_MAX_RUNS_PER_DAY)

    fun setHeadlessMaxRunsPerDay(value: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(headlessMaxRunsPerDay = value.coerceIn(0, MAX_HEADLESS_RUNS_PER_DAY)) }
        }
    }

    /** Global pause (epoch ms; 0 = resume). */
    fun setAutomationsPausedUntil(untilMs: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            var previousUntilMs = 0L
            settingsStore.update { settings ->
                previousUntilMs = settings.automationsPausedUntilMs
                settings.copy(automationsPausedUntilMs = untilMs)
            }
            // Fires armed during the pause wait for its old end. Resuming, or ending it sooner,
            // re-arms every job against the new end, leaving a fire that is running alone.
            if (untilMs < previousUntilMs) scheduler.rearmAllEnabled()
        }
    }

    fun setNotifyOnSuccess(value: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { it.copy(cronNotifyOnSuccess = value) }
        }
    }

    /**
     * Turns a job on or off through the scheduler, so its alarm and pending work follow at once.
     * [onDone] gets false when the job could not be turned on (it can never fire again) or is gone.
     */
    fun setEnabled(id: String, enabled: Boolean, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val applied = scheduler.setEnabled(id, enabled)
            withContext(Dispatchers.Main) { onDone(applied) }
        }
    }

    /**
     * Deletes the job and its history, then cancels its pending work. [onDone] gets false when the
     * database refused, so the screen stays and says so instead of the app crashing; the job then
     * keeps its schedule, because the cancel comes last.
     */
    fun delete(id: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = try {
                runRepository.deleteAllForJob(id)
                repository.deleteById(id)
                scheduler.cancel(id)
                true
            } catch (e: SQLException) {
                Log.w(TAG, "deleting job $id failed", e)
                false
            }
            // Callers pass UI work (nav.popBackStack) — must not run on the IO dispatcher.
            withContext(Dispatchers.Main) { onDone(deleted) }
        }
    }

    /**
     * Saves the job screen's editor. [fields] holds only what he changed, under edit_job's names,
     * and goes the same way as edit_job: checked, stored (a new time or prompt cancels the job's
     * approvals) and re-armed without stopping a run in progress. [onDone] gets null when saved,
     * otherwise why not.
     */
    fun saveEdit(id: String, fields: JsonObject, onDone: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val refusal = try {
                val job = repository.getById(id)
                when {
                    job == null -> "no job with id '$id'"
                    fields.isEmpty() -> null
                    // Known tools: none beyond the job's own, which validateJobEdit accepts as stored.
                    else -> when (val outcome = saveJobEdit(repository, scheduler, job, fields) { emptyList() }) {
                        is JobEditOutcome.Saved -> null
                        is JobEditOutcome.Refused -> outcome.detail
                    }
                }
            } catch (e: SQLException) {
                Log.w(TAG, "saving an edit to job $id failed", e)
                e.message ?: e.javaClass.simpleName
            }
            withContext(Dispatchers.Main) { onDone(refusal) }
        }
    }

    /** Manually fire — same path as the LLM's trigger_job_now tool. */
    suspend fun runNow(id: String): RunNowOutcome {
        val job = repository.getById(id) ?: return RunNowOutcome.NotFound
        if (!job.enabled) return RunNowOutcome.Disabled
        scheduler.triggerNow(id)
        return RunNowOutcome.Fired
    }

    /** Toggle the parked-approval policy for a job. */
    suspend fun setAskPolicy(id: String, ask: Boolean) {
        val job = repository.getById(id) ?: return
        repository.update(job.copy(askPolicy = if (ask) "ask" else null))
    }

    /**
     * Brief round — create or re-time the "Daily brief" preset. Stable id: re-creating
     * updates the same row and preserves its run history (companion semantics). Optionally
     * enables the Calendar / Weather local tools on the current assistant first, since the
     * brief depends on them.
     */
    fun createDailyBrief(
        hour: Int,
        minute: Int,
        city: String?,
        enableCalendar: Boolean,
        enableWeather: Boolean,
        jobName: String,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.getCurrentAssistant()
            val additions = buildList {
                if (enableCalendar && LocalToolOption.Calendar !in assistant.localTools) {
                    add(LocalToolOption.Calendar)
                }
                if (enableWeather && LocalToolOption.Weather !in assistant.localTools) {
                    add(LocalToolOption.Weather)
                }
            }
            if (additions.isNotEmpty()) {
                settingsStore.update { current ->
                    current.copy(
                        assistants = current.assistants.map {
                            if (it.id == assistant.id) it.copy(localTools = it.localTools + additions)
                            else it
                        },
                    )
                }
            }
            val base = DailyBriefJob.build(
                assistantId = assistant.id.toString(),
                hour = hour,
                minute = minute,
                city = city?.trim()?.takeIf { it.isNotEmpty() },
                nowMs = System.currentTimeMillis(),
                name = jobName,
            )
            val existing = repository.getById(base.id)
            val job = if (existing == null) {
                base
            } else {
                // Preserve run history when only the time / city changes.
                base.copy(
                    createdAtMs = existing.createdAtMs,
                    runsSoFar = existing.runsSoFar,
                    lastRunAtMs = existing.lastRunAtMs,
                    nextRunAtMs = existing.nextRunAtMs,
                )
            }
            repository.upsert(job)
            scheduler.cancel(job.id)
            scheduler.schedule(job)
        }
    }

    /**
     * The research-digest preset: one stable-id LLM job calling the
     * snippet-only research_digest tool on a standing topic.
     */
    fun createResearchDigest(hour: Int, minute: Int, topic: String, jobName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.getCurrentAssistant()
            // The digest's research_digest tool rides the per-assistant
            // enableWebSearch gate; creating a digest on an assistant with web search off
            // made unattended runs fail silently. Mirror the daily-brief pattern (which
            // adds its local tools) by ensuring the flag.
            if (!assistant.enableWebSearch) {
                settingsStore.update { current ->
                    current.copy(
                        assistants = current.assistants.map {
                            if (it.id == assistant.id) it.copy(enableWebSearch = true) else it
                        },
                    )
                }
            }
            val base = me.rerere.rikkahub.data.brief.ResearchDigestJob.build(
                assistantId = assistant.id.toString(),
                hour = hour,
                minute = minute,
                topic = topic,
                nowMs = System.currentTimeMillis(),
                name = jobName,
            )
            val existing = repository.getById(base.id)
            val job = if (existing == null) {
                base
            } else {
                // Preserve run history when only the time / topic changes.
                base.copy(
                    createdAtMs = existing.createdAtMs,
                    runsSoFar = existing.runsSoFar,
                    lastRunAtMs = existing.lastRunAtMs,
                    nextRunAtMs = existing.nextRunAtMs,
                )
            }
            repository.upsert(job)
            scheduler.cancel(job.id)
            scheduler.schedule(job)
        }
    }

    enum class RunNowOutcome { Fired, NotFound, Disabled }

    private companion object {
        const val TAG = "ScheduledJobsVM"
    }
}

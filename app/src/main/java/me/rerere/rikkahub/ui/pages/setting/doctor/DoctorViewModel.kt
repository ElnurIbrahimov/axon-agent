package me.rerere.rikkahub.ui.pages.setting.doctor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DoctorViewModel(
    private val app: Context,
    private val checks: DoctorChecks,
    private val bugReportBuilder: me.rerere.rikkahub.reliability.BugReportBuilder,
) : ViewModel() {

    data class State(
        val results: List<DoctorCheck> = emptyList(),
        val running: Boolean = false,
        val lastRunAtMs: Long? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init { runAll() }

    /** [reuseSinceMs]: set when this run is the one again for a check still running before ([DoctorChecks.runAll]). */
    fun runAll(reuseSinceMs: Long? = null) {
        if (_state.value.running) return
        viewModelScope.launch {
            val startedAtMs = System.currentTimeMillis()
            _state.value = _state.value.copy(running = true)
            val results = runCatching { checks.runAll(reuseSinceMs) }
                .getOrElse { t ->
                    listOf(
                        DoctorCheck(
                            id = "doctor.error",
                            category = DoctorCategory.Diagnostics,
                            label = "Doctor itself errored",
                            detail = "${t::class.simpleName}: ${t.message ?: "(no message)"}",
                            severity = Severity.FAIL,
                        )
                    )
                }
            _state.value = State(
                results = results,
                running = false,
                lastRunAtMs = System.currentTimeMillis(),
            )
            // A check still running past its deadline (a large database's integrity scan): its
            // answer shows as soon as it lands, also when it landed while the rest of this run went
            // on. The run again shows that answer, whatever it was, and starts no second scan.
            if (awaitRowAnswers(results)) runAll(reuseSinceMs = startedAtMs)
        }
    }

    suspend fun applyAutoFix(fix: FixAction.AutoFix): AutoFixResult =
        runCatching { fix.run() }.getOrElse {
            AutoFixResult(ok = false, message = "${it::class.simpleName}: ${it.message.orEmpty()}")
        }.also {
            // Re-run all checks so the fix's effect shows up.
            runAll()
        }

    /** Plain-text dump suitable for copying to a support chat. Shared formatter. */
    fun buildReport(): String = DoctorReport.format(app, _state.value.results)

    /**
     * Builds the shareable diagnostic bundle: the standard bug report (meta + redacted
     * logcat + README) plus the current Doctor results as doctor.txt. The extra entry
     * runs through the same secret redaction as logcat inside the builder.
     */
    suspend fun buildBundle(): java.io.File =
        bugReportBuilder.build(extraEntries = mapOf("doctor.txt" to buildReport()))
}

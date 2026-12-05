package me.rerere.rikkahub.ui.pages.timeline

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.YearMonth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.timeline.RecapFacts
import me.rerere.rikkahub.data.timeline.RecapSources
import me.rerere.rikkahub.data.timeline.collectRecap

private const val TAG = "RecapVM"

/**
 * D-9 program Phase 9 - backs the monthly recap sheet: counts-only aggregation over the
 * timeline stores for the selected month. Deterministic; no LLM anywhere in this path.
 */
class RecapVM(
    db: AppDatabase,
) : ViewModel() {

    private val sources = object : RecapSources {
        override suspend fun chats(startMs: Long, endMs: Long): Int =
            db.conversationDao().countCreatedBetween(startMs, endMs)

        override suspend fun memories(startMs: Long, endMs: Long): Int =
            db.memoryDao().countCreatedBetween(startMs, endMs)


        override suspend fun artifacts(startMs: Long, endMs: Long): Int =
            db.artifactDao().countCreatedBetween(startMs, endMs)

        override suspend fun researchRuns(startMs: Long, endMs: Long): Int =
            db.researchRunDao().countCreatedBetween(startMs, endMs)

        override suspend fun runs(startMs: Long, endMs: Long): Pair<Int, Int> =
            db.agentRunDao().countByStatusBetween("succeeded", startMs, endMs) to
                db.agentRunDao().countByStatusBetween("failed", startMs, endMs)

        override suspend fun commitmentsDone(startMs: Long, endMs: Long): Int =
            db.commitmentDao().countDoneBetween(startMs, endMs)

        override suspend fun jobsFired(startMs: Long, endMs: Long): Int =
            db.scheduledJobRunDao().countStartedBetween(startMs, endMs)
    }

    /** The selected month; starts at the current one and never moves into the future. */
    val month = MutableStateFlow(YearMonth.now())

    private val _recap = MutableStateFlow(RecapFacts())
    val recap = _recap.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading = _loading.asStateFlow()

    /** A failed aggregation used to render as an empty month. */
    private val _error = MutableStateFlow(false)
    val error = _error.asStateFlow()

    /** Re-run the aggregation for the selected month. */
    fun retry() {
        viewModelScope.launch(Dispatchers.IO) { load(month.value) }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { load(month.value) }
    }

    fun prevMonth() = shift(-1)

    fun nextMonth() {
        val next = month.value.plusMonths(1)
        if (!next.isAfter(YearMonth.now())) shift(1)
    }

    private fun shift(delta: Long) {
        val next = month.value.plusMonths(delta)
        month.value = next
        viewModelScope.launch(Dispatchers.IO) { load(next) }
    }

    private suspend fun load(target: YearMonth) {
        _loading.value = true
        _error.value = false
        runCatching { collectRecap(sources, target) }
            .onSuccess { _recap.value = it }
            .onFailure {
                Log.e(TAG, "recap load failed", it)
                _error.value = true
            }
        _loading.value = false
    }
}

package me.rerere.rikkahub.service

import android.content.Context
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity

/**
 * The background research runs as the chat's research cards use them: watch one, stop it, start a
 * planned one (E12: the cards went through the DAO themselves).
 */
class ResearchRuns(
    private val dao: ResearchRunDao,
    private val checkpoints: ResearchCheckpointStore,
) {
    fun observe(runId: String): Flow<ResearchRunEntity?> = dao.observe(runId)

    suspend fun stop(context: Context, runId: String) = ResearchWork.stop(context, dao, checkpoints, runId)

    suspend fun startPlanned(context: Context, request: ResearchRequest, notes: String?) =
        ResearchWork.startPlanned(context, dao, request, notes)
}

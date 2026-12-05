package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOf
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.commitments.CommitmentStore
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.chat.WaitingOnOwner
import me.rerere.rikkahub.ui.components.message.tools.rememberCardSentence
import me.rerere.rikkahub.ui.pages.runs.agentRunDestination
import me.rerere.rikkahub.ui.pages.runs.agentRunLabel
import me.rerere.rikkahub.ui.pages.today.dueToday
import org.koin.compose.koinInject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

/** U7 - one live row on a new chat's start screen: something waiting, due or running, and where it leads. */
data class StartRow(val kind: Kind, val text: String, val target: Screen?) {
    enum class Kind { WAITING, DUE, RUNNING }
}

/**
 * Up to [max] rows, most pressing first: what waits on the owner in another chat, then what is
 * due today or overdue, then what is running. Empty when nothing is, so the start screen keeps its
 * usual suggestions.
 */
internal fun startRows(
    waiting: List<Pair<WaitingOnOwner, String>>,
    due: List<CommitmentEntity>,
    running: List<Pair<String, Screen?>>,
    currentConversationId: Uuid?,
    max: Int = MAX_START_ROWS,
): List<StartRow> {
    val rows = ArrayList<StartRow>(max)
    waiting.filter { (item, _) -> item.conversationId != currentConversationId }.forEach { (item, words) ->
        rows += StartRow(StartRow.Kind.WAITING, words, Screen.Chat(item.conversationId.toString()))
    }
    due.forEach { rows += StartRow(StartRow.Kind.DUE, it.text, Screen.Commitments) }
    running.forEach { (label, target) -> rows += StartRow(StartRow.Kind.RUNNING, label, target) }
    return rows.take(max)
}

internal const val MAX_START_ROWS = 3

/** The live rows for a new chat, from the same sources as Today. */
@Composable
internal fun rememberStartRows(currentConversationId: Uuid): List<StartRow> {
    val chatService = koinInject<ChatService>()
    val commitments = koinInject<CommitmentStore>()
    val runs = koinInject<AgentRunRepository>()
    val waiting by chatService.waitingOnOwner.collectAsStateWithLifecycle()
    val all by remember(commitments) { commitments.allFlow }.collectAsStateWithLifecycle(initialValue = emptyList())
    val inFlight by remember(runs) { runs.observeInFlight() }.collectAsStateWithLifecycle(initialValue = emptyList<AgentRun>())
    val waitingWords = waiting.map { item ->
        item to stringResource(
            R.string.start_row_waiting,
            if (item.isQuestion) {
                item.question ?: stringResource(R.string.waiting_question_default)
            } else {
                // Each run write recomposes this: the sentence is read once per call, a calendar one off the main thread.
                key(item.tool.toolCallId) { rememberCardSentence(item.tool) }.sentence.text
            },
        )
    }
    val due = remember(all) { dueToday(all, endOfToday()) }
    val dueWords = due.map { it.copy(text = stringResource(R.string.start_row_due, it.text)) }
    val running = inFlight.mapNotNull { run ->
        val label = agentRunLabel(run) ?: return@mapNotNull null
        stringResource(R.string.start_row_running, label) to agentRunDestination(run)
    }
    return startRows(waitingWords, dueWords, running, currentConversationId)
}

private fun endOfToday(zone: ZoneId = ZoneId.systemDefault()): Long =
    LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

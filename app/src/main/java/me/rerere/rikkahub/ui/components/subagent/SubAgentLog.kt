package me.rerere.rikkahub.ui.components.subagent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.data.ai.cost.conversationCost
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.subagent.SubAgentLive
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.runs.agentRunKind
import me.rerere.rikkahub.ui.pages.runs.subAgentChildConversationId
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/*
 * A sub-agent's own chat is a log: the transcript of the work it did, read-only. The composer is
 * replaced by a bar naming who did the work and for which chat, because typing into a live child
 * would race the engine's harvest and run under the child's auto-approve.
 */

/** Who did the work in this chat, and for which chat (its title when it could be read). */
data class SubAgentLogInfo(
    val agentName: String,
    val parentConversationId: String?,
    val parentTitle: String?,
)

/**
 * The log this chat is, or null for an ordinary chat. Follows the registry and the live bus
 * without recomposing the page on their every change: only a change in the answer reaches it.
 * After a restart (nothing in memory) the ledger row of the run that worked here names the parent.
 */
@Composable
fun rememberSubAgentLog(conversationId: Uuid, title: String): SubAgentLogInfo? {
    val registry: SubAgentRegistry = koinInject()
    val ledgerRepo: AgentRunRepository = koinInject()
    val conversationRepo: ConversationRepository = koinInject()
    val id = conversationId.toString()
    val sourceFlow = remember(registry, id, title) {
        combine(registry.runs, SubAgentLive.members) { runs, live ->
            subAgentLogSource(id, title, runs.values, live.values)
        }.distinctUntilChanged()
    }
    // The engine's title says it at once; the flows add the agent and its parent chat.
    val titleOnly = remember(id, title) { subAgentLogSource(id, title, emptyList(), emptyList()) }
    val source by sourceFlow.collectAsStateWithLifecycle(initialValue = titleOnly)
    val current = source ?: return null
    val parent by produceState<Pair<String?, String?>>(current.parentConversationId to null, id, current.parentConversationId) {
        value = withContext(Dispatchers.IO) {
            // Searched by this chat's id in the ledger's metadata, then matched exactly.
            val parentId = current.parentConversationId
                ?: ledgerRepo.search(id, limit = LEDGER_SEARCH_LIMIT).firstOrNull { row ->
                    agentRunKind(row) == AgentRunKind.SubAgent && subAgentChildConversationId(row) == id
                }?.parentRunId
            val parentTitle = parentId?.let { conversationRepo.getTitlesByIds(listOf(it)).firstOrNull()?.title }
            parentId to parentTitle?.takeIf { it.isNotBlank() }
        }
    }
    return SubAgentLogInfo(
        agentName = current.agentName,
        parentConversationId = parent.first,
        parentTitle = parent.second,
    )
}

/** The bar in the composer's place: "Scout's work for 'Agent memory ideas'" and Back. */
@Composable
fun SubAgentLogBar(info: SubAgentLogInfo, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val settings = LocalSettings.current
    val dark = LocalDarkMode.current
    val name = info.agentName.ifBlank { stringResource(R.string.subagent_team_member_fallback) }
    val face = remember(name, settings.assistants, dark) {
        settings.crewFace(name, null, emptyList(), dark)
    }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.appSurfaces.raised,
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SubAgentFace(face = face, state = null, size = 28.dp)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = info.parentTitle?.let { stringResource(R.string.subagent_log_for, name, it) }
                        ?: stringResource(R.string.subagent_log_alone, name),
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.subagent_log_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            AppQuietButton(onClick = onBack, accent = true, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Icon(HugeIcons.ArrowLeft01, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.back), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/**
 * What this chat's sub-agents have spent: their finished chats priced like this one (the ledger
 * names them), plus the live tallies of those still at work. [refreshKey] changes when this chat's
 * own cost does (a join message, a finished foreground team), so the figure catches up then.
 */
@Composable
fun rememberSubAgentChildCost(chatId: Uuid, refreshKey: Any?, modelFor: (Uuid?) -> Model?): CostEstimate? {
    val ledgerRepo: AgentRunRepository = koinInject()
    val conversationRepo: ConversationRepository = koinInject()
    val id = chatId.toString()
    val liveFlow = remember(id) { SubAgentLive.members.map { liveChildCost(it.values, id) }.distinctUntilChanged() }
    val live by liveFlow.collectAsStateWithLifecycle(initialValue = LiveChildCost())
    val latestModelFor by rememberUpdatedState(modelFor)
    val settled by produceState<CostEstimate?>(null, id, refreshKey, live.runningIds) {
        // Several changes land together at the end of a turn: price once they settle.
        delay(CHILD_COST_SETTLE_MS)
        val running = live.runningIds
        value = withContext(Dispatchers.IO) {
            settledSubAgentCost(id, running, ledgerRepo, conversationRepo, latestModelFor)
        }
    }
    val runningCost = live.runningUsd.takeIf { it > 0.0 }?.let { CostEstimate(it, estimated = true) }
    return plusChildCost(settled, runningCost)
}

/**
 * What [chatId]'s finished sub-agents spent: their own chats (the ledger names them), priced like
 * the chat itself; the [running] ones are left out (their live tally counts instead). The phone's
 * header and the web companion's both add it to the chat's own cost.
 */
suspend fun settledSubAgentCost(
    chatId: String,
    running: Set<String>,
    ledgerRepo: AgentRunRepository,
    conversationRepo: ConversationRepository,
    modelFor: (Uuid?) -> Model?,
): CostEstimate? {
    val children = ledgerRepo.getChildren(chatId)
        .filter { agentRunKind(it) == AgentRunKind.SubAgent && it.domainId !in running }
        .mapNotNull { subAgentChildConversationId(it) }
        .distinct()
        .takeLast(MAX_PRICED_CHILDREN)
    return sumCosts(
        children.map { child ->
            val uuid = try {
                Uuid.parse(child)
            } catch (notAnId: IllegalArgumentException) {
                null
            }
            uuid?.let { conversationRepo.getConversationById(it) }?.let { conversation ->
                conversationCost(conversation.messageNodes.flatMap { it.messages }, modelFor)
            }
        },
    )
}

private const val LEDGER_SEARCH_LIMIT = 10
private const val MAX_PRICED_CHILDREN = 40
private const val CHILD_COST_SETTLE_MS = 400L

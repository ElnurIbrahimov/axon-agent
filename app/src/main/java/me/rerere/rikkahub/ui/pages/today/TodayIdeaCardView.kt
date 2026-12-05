package me.rerere.rikkahub.ui.pages.today

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaRevivalCard
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Memory plan Batch 3 - the Today card "A new paper may revive an idea", after the memory cards:
 * the idea, the one-line reason, and Open report / Revive / Dismiss, with its own "Fewer of these?".
 */
internal fun LazyListScope.ideaRevivalCard(
    card: IdeaRevivalCard?,
    askFewer: Set<String>,
    vm: TodayVM,
    onOpenReport: (String) -> Unit,
) {
    if (card == null) return
    item(key = "memory-idea-revival") {
        IdeaRevivalCardView(
            card = card,
            onOpenReport = {
                vm.openedIdeaReport()
                onOpenReport(card.runId)
            },
            onRevive = vm::reviveIdea,
            onDismiss = vm::dismissIdea,
            modifier = appItemMotion(),
        )
    }
    if (ProactiveFeedback.IDEA_REVIVAL in askFewer) {
        item(key = "fewer-" + ProactiveFeedback.IDEA_REVIVAL) {
            FewerRow(onDecide = { vm.decideFewer(ProactiveFeedback.IDEA_REVIVAL, it) }, modifier = appItemMotion())
        }
    }
}

@Composable
private fun IdeaRevivalCardView(
    card: IdeaRevivalCard,
    onOpenReport: () -> Unit,
    onRevive: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TodayKicker(
                text = stringResource(R.string.today_idea_title),
                icon = HugeIcons.Sparkles,
                tint = MaterialTheme.appSurfaces.iconTint(5),
            )
            // His idea, in the serif.
            Text(card.ideaText, style = MaterialTheme.typography.titleLarge, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Text(
                text = card.line,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.today_idea_dismiss)) }
                AppQuietButton(onClick = onOpenReport) { Text(stringResource(R.string.today_idea_open_report)) }
                AppPrimaryButton(onClick = onRevive) { Text(stringResource(R.string.ideas_action_revive)) }
            }
        }
    }
}

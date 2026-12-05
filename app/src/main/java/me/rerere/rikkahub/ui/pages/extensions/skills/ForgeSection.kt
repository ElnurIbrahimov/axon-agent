package me.rerere.rikkahub.ui.pages.extensions.skills

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.forge.ForgeProposal
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Forge round - the foundry's review surface inside the Skills page. Proposals are
 * PROPOSE-ONLY: Approve installs the staged skill into the live skills directory (with a
 * `.forge-meta.json` provenance marker), Reject discards it. Nothing here runs on its own.
 */
@Composable
internal fun ForgeSection(
    enabled: Boolean,
    proposals: List<ForgeProposal>,
    lastRunAtMs: Long,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onApprove: (ForgeProposal) -> Unit,
    onReject: (ForgeProposal) -> Unit,
    checks: List<SkillsVM.SkillCheckRow> = emptyList(),
    onCheck: (String) -> Unit = {},
    onRollBack: (String) -> Unit = {},
) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.forge_section_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.forge_section_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.forge_toggle_label),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(checked = enabled, onCheckedChange = onToggle)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppQuietButton(onClick = onRunNow, accent = true) {
                    Text(stringResource(R.string.forge_run_now))
                }
                Text(
                    text = if (lastRunAtMs <= 0L) {
                        stringResource(R.string.forge_last_run_never)
                    } else {
                        stringResource(
                            R.string.forge_last_run,
                            DateUtils.getRelativeTimeSpanString(lastRunAtMs).toString(),
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (proposals.isEmpty()) {
                Text(
                    text = stringResource(R.string.forge_no_proposals),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // A manual run used to produce no visible result when nothing
                // was staged; state the actual requirements so "Run now" returning empty
                // reads as an answer, not silence.
                if (lastRunAtMs > 0L) {
                    Text(
                        text = stringResource(
                            R.string.forge_no_proposals_hint,
                            me.rerere.rikkahub.data.forge.ForgeEngine.MIN_RUNS_TO_FORGE,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                proposals.forEach { proposal ->
                    ForgeProposalCard(
                        proposal = proposal,
                        onApprove = { onApprove(proposal) },
                        onReject = { onReject(proposal) },
                    )
                }
            }
            if (checks.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.forge_skills_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    text = stringResource(R.string.forge_checks_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                checks.forEach { row ->
                    SkillCheckLine(row = row, onCheck = { onCheck(row.name) }, onRollBack = { onRollBack(row.name) })
                }
            }
        }
    }
}

@Composable
private fun ForgeProposalCard(
    proposal: ForgeProposal,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    // A flat raised tile inside the Forge card, not a second card with its own shadow.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.appSurfaces.raised)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val improving = proposal.kind == ForgeProposal.KIND_IMPROVE
        // Memory plan 4.3 - a skill drafted from one of his habits; its rationale is the habit itself.
        if (proposal.kind == ForgeProposal.KIND_HABIT) {
            Text(
                text = stringResource(R.string.forge_habit_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.appSurfaces.onAccentContainer,
            )
        }
        Text(
            text = if (improving) stringResource(R.string.forge_improve_title, proposal.skillName) else proposal.title,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = proposal.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (proposal.rationale.isNotBlank()) {
            Text(
                text = proposal.rationale,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val card = proposal.scorecard
        if (card != null) {
            Scorecard(card = card, baseline = proposal.baseline)
        }
        val testPassed = proposal.testPassed
        if (card == null) Text(
            text = when (testPassed) {
                true -> stringResource(R.string.forge_test_passed)
                false -> stringResource(R.string.forge_test_failed)
                null -> stringResource(R.string.forge_test_untested)
            },
            style = MaterialTheme.typography.labelSmall,
            color = when (testPassed) {
                true -> MaterialTheme.appSurfaces.onAccentContainer
                false -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (card == null && testPassed == false && proposal.testNotes.isNotBlank()) {
            Text(
                text = proposal.testNotes,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppQuietButton(onClick = onReject) {
                Text(stringResource(R.string.forge_reject))
            }
            AppQuietButton(onClick = onApprove, accent = true) {
                Text(stringResource(R.string.forge_approve))
            }
        }
    }
}

@Composable
private fun Scorecard(card: me.rerere.rikkahub.data.forge.Scorecard, baseline: me.rerere.rikkahub.data.forge.Scorecard?) {
    var open by remember(card) { mutableStateOf(false) }
    Text(
        text = if (baseline != null) {
            stringResource(R.string.forge_improve_scores, baseline.label, card.label)
        } else {
            stringResource(R.string.forge_scorecard, card.label)
        },
        style = MaterialTheme.typography.labelMedium,
        color = if (card.passed == card.total) MaterialTheme.appSurfaces.onAccentContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    AppQuietButton(onClick = { open = !open }) {
        Text(stringResource(if (open) R.string.forge_hide_cases else R.string.forge_show_cases))
    }
    if (open) {
        card.cases.forEach { case ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = (if (case.passed) "\u2713 " else "\u2717 ") + case.input.take(140),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (case.passed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
                if (case.reason.isNotBlank()) {
                    Text(
                        text = "${case.score.toInt()}/10 \u00b7 ${case.reason}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SkillCheckLine(row: SkillsVM.SkillCheckRow, onCheck: () -> Unit, onRollBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = row.name, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = stringResource(R.string.forge_skill_version, row.version) + " \u00b7 " +
                    (row.score?.let { stringResource(R.string.forge_skill_score, it) } ?: stringResource(R.string.forge_skill_unchecked)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (row.canRollBack) {
            AppQuietButton(onClick = onRollBack) { Text(stringResource(R.string.forge_rollback)) }
        }
        AppQuietButton(onClick = onCheck, enabled = !row.checking, accent = true) {
            Text(stringResource(if (row.checking) R.string.forge_checking else R.string.forge_check))
        }
    }
}

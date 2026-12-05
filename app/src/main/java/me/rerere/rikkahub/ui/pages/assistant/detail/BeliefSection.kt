package me.rerere.rikkahub.ui.pages.assistant.detail

import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.belief.BeliefDefaults
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.ai.memory.belief.ConfidenceWord
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.confidenceWord
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.humanDay
import me.rerere.rikkahub.ui.theme.appSurfaces

private const val TAG = "BeliefSection"

/** The sheet lists this many of the newest evidence rows. */
private const val BELIEF_EVIDENCE_SHOWN = 10

/**
 * Memory plan 1.7 - what "How I know" shows: the belief (stored, or [BeliefDefaults] for a row the
 * night has not backfilled yet) and its newest evidence.
 */
internal data class BeliefDetail(
    val view: BeliefView,
    val evidence: List<BeliefEvidenceLine>,
)

/** One evidence row: for (+1), against (-1) or a neutral note (0). */
internal data class BeliefEvidenceLine(
    val polarity: Int,
    val channel: String,
    val note: String?,
    val atMs: Long,
)

/** Loads "How I know" for [memory]; null when the store keeps no beliefs or the read fails (logged). */
internal suspend fun loadBeliefDetail(repository: MemoryRepository, memory: AssistantMemory): BeliefDetail? {
    val ledger = repository.beliefs ?: return null
    return try {
        val view = ledger.view(memory.id) ?: BeliefDefaults.of(
            memoryId = memory.id,
            tags = memory.tags,
            pinned = memory.pinned,
            reviewedAt = memory.reviewedAt,
            content = memory.content,
        )
        val evidence = ledger.evidence(memory.id, limit = BELIEF_EVIDENCE_SHOWN).map { row ->
            BeliefEvidenceLine(polarity = row.polarity, channel = row.channel, note = row.note, atMs = row.atMs)
        }
        BeliefDetail(view = view, evidence = evidence)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "loading how-I-know for #${memory.id} failed", e)
        null
    }
}

/** "Don't bring this up": a quiet row never reaches a prompt and is never asked about. */
internal suspend fun setBeliefQuiet(repository: MemoryRepository, memoryId: Int, quiet: Boolean) {
    val ledger = repository.beliefs ?: return
    try {
        ledger.setQuiet(memoryId, quiet)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "quiet toggle failed for #$memoryId", e)
    }
}

/** Where the belief came from, for every source but a dated "You told me on …". */
internal fun beliefSourceLabel(source: BeliefSource): Int = when (source) {
    BeliefSource.SAID -> R.string.memory_belief_said
    BeliefSource.OWNER -> R.string.memory_belief_owner
    BeliefSource.ADVICE -> R.string.memory_belief_advice
    BeliefSource.SEEN -> R.string.memory_belief_seen
    BeliefSource.DID -> R.string.memory_belief_did
    BeliefSource.INFERRED -> R.string.memory_belief_inferred
}

internal fun beliefConfidenceLabel(word: ConfidenceWord): Int = when (word) {
    ConfidenceWord.SURE -> R.string.memory_belief_sure
    ConfidenceWord.FAIRLY_SURE -> R.string.memory_belief_fairly_sure
    ConfidenceWord.UNSURE -> R.string.memory_belief_unsure
}

internal fun beliefEvidenceLabel(channel: String): Int = when (channel) {
    EvidenceChannel.OWNER -> R.string.memory_belief_ev_owner
    EvidenceChannel.SAID -> R.string.memory_belief_ev_said
    EvidenceChannel.OBSERVED -> R.string.memory_belief_ev_observed
    EvidenceChannel.RETEST -> R.string.memory_belief_ev_retest
    EvidenceChannel.FORECAST -> R.string.memory_belief_ev_forecast
    EvidenceChannel.DID -> R.string.memory_belief_ev_did
    EvidenceChannel.CONTRADICTION -> R.string.memory_belief_ev_contradiction
    else -> R.string.memory_belief_ev_other
}

/** "3 Nov" this year, "3 Nov 2025" otherwise, in the phone's locale. */
private fun beliefDay(ms: Long): String = humanDay(ms)

/** Which dot an evidence row gets on the timeline. */
internal enum class EvidenceDot { FOR, AGAINST, NOTE }

internal fun evidenceDot(polarity: Int): EvidenceDot = when {
    polarity > 0 -> EvidenceDot.FOR
    polarity < 0 -> EvidenceDot.AGAINST
    else -> EvidenceDot.NOTE
}

/** The "for" share of the for/against bar; null when there is no evidence either way. */
internal fun forShare(support: Int, against: Int): Float? {
    val total = support.coerceAtLeast(0) + against.coerceAtLeast(0)
    return if (total == 0) null else support.coerceAtLeast(0).toFloat() / total
}

/**
 * "How I know", as an evidence timeline: where the memory came from, how sure Axon is with a
 * for/against bar, then the evidence as dots on a line (sage for, clay against, grey notes) under a
 * hollow dot for the next check. Two actions: This is wrong, and Don't bring this up.
 */
@Composable
internal fun BeliefSection(
    detail: BeliefDetail,
    /** When the memory was written: the day he told it. */
    toldAt: Long?,
    onToggleQuiet: () -> Unit,
    onWrong: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = detail.view
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.memory_belief_title),
            style = MaterialTheme.typography.titleMedium,
        )
        val source = if (view.source == BeliefSource.SAID && toldAt != null) {
            stringResource(R.string.memory_belief_said_on, beliefDay(toldAt))
        } else {
            stringResource(beliefSourceLabel(view.source))
        }
        val hedge = view.hedge?.trim()?.takeIf { it.isNotEmpty() }
        Text(
            text = if (hedge != null) stringResource(R.string.memory_belief_hedged, source, hedge) else source,
            style = MaterialTheme.typography.bodyMedium,
        )
        SurenessBar(
            word = stringResource(beliefConfidenceLabel(confidenceWord(view.confidence))),
            support = view.support,
            against = view.against,
        )
        if (view.quiet) {
            Text(
                text = stringResource(R.string.memory_belief_quiet_on),
                style = MaterialTheme.typography.labelMedium,
                // Small text: the accent text colour reads on the sheet where primary would not.
                color = MaterialTheme.appSurfaces.onAccentContainer,
            )
        }
        val next = view.nextTestAt
        if (detail.evidence.isNotEmpty() || next != null) {
            Text(
                text = stringResource(R.string.memory_belief_evidence_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column {
                val rows = detail.evidence.size + if (next != null) 1 else 0
                if (next != null) {
                    EvidenceStop(
                        dot = null,
                        label = stringResource(R.string.memory_belief_next_check, beliefDay(next)),
                        date = null,
                        note = null,
                        first = true,
                        last = rows == 1,
                    )
                }
                val offset = if (next != null) 1 else 0
                detail.evidence.forEachIndexed { i, line ->
                    val index = i + offset
                    EvidenceStop(
                        dot = evidenceDot(line.polarity),
                        label = stringResource(beliefEvidenceLabel(line.channel)),
                        date = beliefDay(line.atMs),
                        note = line.note?.takeIf { it.isNotBlank() },
                        first = index == 0,
                        last = index == rows - 1,
                    )
                }
            }
        }
        view.lastTestedAt?.let { last ->
            Text(
                text = stringResource(R.string.memory_belief_last_checked, beliefDay(last)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppSecondaryButton(onClick = onWrong) {
                Text(stringResource(R.string.memory_belief_wrong))
            }
            AppQuietButton(onClick = onToggleQuiet) {
                Text(stringResource(if (view.quiet) R.string.memory_belief_unquiet else R.string.memory_belief_quiet))
            }
        }
    }
}

/** The sureness word and a sage-for, clay-against bar, with the counts under it; the word alone with no evidence. */
@Composable
private fun SurenessBar(word: String, support: Int, against: Int) {
    val share = forShare(support, against)
    val sage = MaterialTheme.appSurfaces.success
    val clay = MaterialTheme.colorScheme.primary
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text = word, style = MaterialTheme.typography.titleSmall)
            if (share != null) {
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(8.dp)
                        .clip(CircleShape),
                ) {
                    val split = size.width * share
                    drawRect(color = clay, topLeft = Offset(split, 0f), size = Size(size.width - split, size.height))
                    drawRect(color = sage, size = Size(split, size.height))
                }
            }
        }
        if (share != null) {
            Text(
                text = stringResource(R.string.memory_belief_counts, support, against),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * One stop on the evidence line: a dot ([dot] null draws the hollow "next check" ring) on a
 * vertical hairline that joins it to the rows above and below, the label and the day.
 */
@Composable
private fun EvidenceStop(dot: EvidenceDot?, label: String, date: String?, note: String?, first: Boolean, last: Boolean) {
    val line = MaterialTheme.colorScheme.outlineVariant
    val color = when (dot) {
        EvidenceDot.FOR -> MaterialTheme.appSurfaces.success
        EvidenceDot.AGAINST -> MaterialTheme.colorScheme.primary
        EvidenceDot.NOTE, null -> MaterialTheme.colorScheme.outline
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Canvas(
            modifier = Modifier
                .width(14.dp)
                .fillMaxHeight(),
        ) {
            val x = size.width / 2f
            val dotY = 10.dp.toPx()
            val stroke = 1.5.dp.toPx()
            if (!first) drawLine(line, Offset(x, 0f), Offset(x, dotY), strokeWidth = stroke)
            if (!last) drawLine(line, Offset(x, dotY), Offset(x, size.height), strokeWidth = stroke)
            val radius = 5.dp.toPx()
            if (dot == null) {
                drawCircle(color = color, radius = radius - stroke / 2f, center = Offset(x, dotY), style = Stroke(width = stroke))
            } else {
                drawCircle(color = color, radius = radius, center = Offset(x, dotY))
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (last) 0.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (dot == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (date != null) {
                    Text(
                        text = date,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

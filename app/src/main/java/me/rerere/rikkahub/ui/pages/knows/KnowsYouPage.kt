package me.rerere.rikkahub.ui.pages.knows

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.selfmodel.Lesson
import me.rerere.rikkahub.ui.components.ui.AppBarChart
import me.rerere.rikkahub.ui.components.ui.AppBarRow
import me.rerere.rikkahub.ui.components.ui.AppCalibrationPlot
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardDeck
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppRing
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.CalibrationPoint
import me.rerere.rikkahub.ui.components.ui.DeckStamps
import me.rerere.rikkahub.ui.components.ui.DeckSwipe
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.components.ui.humanDay
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/**
 * Memory plan Batch 2 - "How well Axon knows you", as an instrument panel: a score ring, one bar
 * per area, the calibration plot (how sure against how right), misses as a strip of cards, the
 * days it could not see, the redo rate, and the habits as a swipe deck. Scores come only from
 * guesses already checked; a guess is never shown before its day is over. Batch 4 adds the
 * self-model he can read and the lessons he can delete, while his self-model switch is on.
 */
@Composable
fun KnowsYouPage(vm: KnowsYouVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val noted by vm.noted.collectAsStateWithLifecycle()
    // Habits pushed up (skipped) go to the back of the deck, in the order he skipped them.
    var skipped by remember { mutableStateOf(emptyList<Int>()) }

    AppPage(title = stringResource(R.string.knows_title)) { padding ->
        if (state.loading) {
            SkeletonList(modifier = Modifier.fillMaxSize().padding(padding))
        } else LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero") { HeroCard(state.areas, modifier = appItemMotion()) }
            item(key = "intro") {
                Text(
                    text = stringResource(R.string.knows_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = appItemMotion().padding(horizontal = AppSpacing.l),
                )
            }

            if (state.areas.isNotEmpty()) {
                header("areas", R.string.knows_areas_title)
                item(key = "areas") { AreaBars(state.areas, modifier = appItemMotion()) }
            }

            if (state.reliability.isNotEmpty()) {
                header("reliability", R.string.knows_reliability_title)
                item(key = "reliability") { CalibrationCard(state.reliability, modifier = appItemMotion()) }
            }

            header("misses", R.string.knows_misses_title)
            if (state.misses.isEmpty()) {
                quiet("misses-none", R.string.knows_misses_empty)
            } else {
                item(key = "misses") { MissesStrip(state.misses, modifier = appItemMotion()) }
            }

            state.gaps?.let { gaps ->
                header("gaps", R.string.knows_gaps_title)
                item(key = "gaps") { GapsCard(gaps, modifier = appItemMotion()) }
            }

            // Hidden until there is something to draw: an empty chart is worse than none.
            if (state.redo.any { it.replies > 0 }) {
                header("redo", R.string.knows_redo_title)
                item(key = "redo") { RedoCard(state.redo, modifier = appItemMotion()) }
            }

            header("habits", R.string.knows_habits_title)
            val deck = habitDeckOrder(state.habits, noted, skipped)
            when {
                state.habits.isEmpty() -> quiet("habits-none", R.string.knows_habits_empty)
                deck.isEmpty() -> item(key = "habits-noted") { HabitsDone(modifier = appItemMotion()) }
                else -> item(key = "habits") {
                    HabitDeck(
                        habits = deck,
                        onAnswer = { habit, answer -> vm.answerHabit(habit, answer) },
                        onSkip = { habit -> skipped = skipped - habit.memoryId + habit.memoryId },
                        onDontUse = { habit -> vm.dontUseHabit(habit) },
                        modifier = appItemMotion(),
                    )
                }
            }

            // Memory plan 4.4 - only while his self-model switch is on; otherwise one line says where it is.
            if (state.selfModelOn) {
                header("self-model", R.string.knows_self_model_title)
                item(key = "self-model") { SelfModelCard(state.selfModelText, modifier = appItemMotion()) }

                header("lessons", R.string.knows_lessons_title)
                if (state.lessons.isEmpty()) {
                    quiet("lessons-none", R.string.knows_lessons_empty)
                } else {
                    items(state.lessons, key = { "lesson-" + it.id }) { lesson ->
                        LessonCard(lesson = lesson, onDelete = { vm.deleteLesson(lesson) }, modifier = appItemMotion())
                    }
                }
            } else {
                item(key = "self-model-off") {
                    Text(
                        text = stringResource(R.string.knows_self_model_off),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = appItemMotion().padding(start = AppSpacing.l, end = AppSpacing.l, top = AppSpacing.m),
                    )
                }
            }
        }
    }
}

private fun LazyListScope.header(key: String, title: Int) {
    item(key = "h-$key") {
        AppSectionHeader(text = stringResource(title), modifier = appItemMotion())
    }
}

private fun LazyListScope.quiet(key: String, text: Int) {
    item(key = key) {
        Text(
            text = stringResource(text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = appItemMotion().padding(horizontal = AppSpacing.l),
        )
    }
}

/** The overall score: the areas' scores weighted by their guesses; null before any is scored. */
internal fun overallScorePct(areas: List<AreaRow>): Int? {
    val scored = areas.filter { it.scorePct != null && it.n > 0 }
    val guesses = scored.sumOf { it.n }
    if (guesses == 0) return null
    return (scored.sumOf { it.scorePct!!.toDouble() * it.n } / guesses).roundToInt()
}

/** A reliability bin as a plot point: the middle of its "how sure" range against how right. */
internal fun ReliabilityRow.toPoint(): CalibrationPoint =
    CalibrationPoint(sure = (loPct + hiPct) / 200f, right = rightPct / 100f, n = n)

/** The habits still to answer, the skipped ones at the back in the order he skipped them. */
internal fun habitDeckOrder(habits: List<HabitRow>, noted: Set<Int>, skipped: List<Int>): List<HabitRow> =
    habits.filter { it.memoryId !in noted }.sortedBy { skipped.indexOf(it.memoryId) }

@Composable
private fun areaName(area: String): String = when (area) {
    "work" -> stringResource(R.string.knows_area_work)
    "people" -> stringResource(R.string.knows_area_people)
    "commitments" -> stringResource(R.string.knows_area_commitments)
    "routine" -> stringResource(R.string.knows_area_routine)
    "places" -> stringResource(R.string.knows_area_places)
    "axon" -> stringResource(R.string.knows_area_axon)
    else -> area
}

@Composable
private fun channelName(channel: String): String = when (channel) {
    "phone_on" -> stringResource(R.string.knows_channel_phone_on)
    "places" -> stringResource(R.string.knows_channel_places)
    "calls" -> stringResource(R.string.knows_channel_calls)
    "sms" -> stringResource(R.string.knows_channel_sms)
    "calendar" -> stringResource(R.string.knows_channel_calendar)
    "chat" -> stringResource(R.string.knows_channel_chat)
    "usage" -> stringResource(R.string.knows_channel_usage)
    else -> channel
}

/** The hero: a terracotta ring with the overall score in the serif, and what it is out of. */
@Composable
private fun HeroCard(areas: List<AreaRow>, modifier: Modifier = Modifier) {
    val score = overallScorePct(areas)
    val guesses = areas.filter { it.scorePct != null }.sumOf { it.n }
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            AppRing(fraction = score?.let { it / 100f }) {
                Text(
                    text = score?.let { stringResource(R.string.knows_percent, it) } ?: "–",
                    style = MaterialTheme.typography.headlineMedium,
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (score == null) {
                    Text(
                        text = stringResource(R.string.knows_areas_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(text = stringResource(R.string.knows_hero_title), style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = pluralStringResource(R.plurals.knows_area_guesses, guesses, guesses),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** One bar per area: its score, how many guesses, and whether it beats "same as usual". */
@Composable
private fun AreaBars(areas: List<AreaRow>, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            areas.forEach { row ->
                val count = pluralStringResource(R.plurals.knows_area_guesses, row.n, row.n)
                val status = when {
                    row.learning -> stringResource(R.string.knows_learning)
                    row.verdict == HabitVerdict.BETTER -> stringResource(R.string.knows_better_than_habit)
                    row.verdict == HabitVerdict.WORSE -> stringResource(R.string.knows_worse_than_habit)
                    else -> null
                }
                AppBarRow(
                    label = areaName(row.area),
                    fraction = row.scorePct?.let { it / 100f },
                    value = row.scorePct?.let { stringResource(R.string.knows_percent, it) }
                        ?: stringResource(R.string.knows_area_no_score),
                    caption = listOfNotNull(count, status).joinToString(" · "),
                    color = if (row.verdict == HabitVerdict.WORSE) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }
    }
}

/** How sure against how right, with the diagonal as perfect honesty; the sentences are its voice. */
@Composable
private fun CalibrationCard(rows: List<ReliabilityRow>, modifier: Modifier = Modifier) {
    val spoken = rows.map { row ->
        stringResource(
            R.string.knows_reliability_line,
            stringResource(R.string.knows_range, row.loPct, row.hiPct),
            stringResource(R.string.knows_percent, row.rightPct),
            row.n,
        )
    }.joinToString(". ")
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AppCalibrationPlot(
                points = rows.map { it.toPoint() },
                sureLabel = stringResource(R.string.knows_calibration_sure),
                rightLabel = stringResource(R.string.knows_calibration_right),
                description = spoken,
            )
            Text(
                text = stringResource(R.string.knows_calibration_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What it got wrong lately, as a strip of cards to thumb through. */
@Composable
private fun MissesStrip(misses: List<MissRow>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        misses.forEach { miss ->
            AppCard(modifier = Modifier.width(260.dp), contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = humanDay(miss.day),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = miss.statement,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    miss.note?.let { note ->
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** The blind spots as one row of chips ("Places: 2 days"), not a list of sentences. */
@Composable
private fun GapsCard(gaps: List<GapRow>, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        if (gaps.isEmpty()) {
            Text(stringResource(R.string.knows_gaps_none), style = MaterialTheme.typography.bodyMedium)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.knows_gaps_caption),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    gaps.forEach { gap ->
                        Text(
                            text = pluralStringResource(R.plurals.knows_gap_days, gap.days, channelName(gap.channel), gap.days),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(MaterialTheme.appSurfaces.raised)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The weekly redo rate as bars, oldest on the left; lower is better. */
@Composable
private fun RedoCard(weeks: List<RedoWeek>, modifier: Modifier = Modifier) {
    val oldestFirst = weeks.reversed()
    val spoken = oldestFirst.map { week ->
        val rate = week.ratePct
        humanDay(week.weekStart) + ": " + if (rate == null) {
            stringResource(R.string.knows_redo_no_replies)
        } else {
            stringResource(R.string.knows_percent, rate)
        }
    }.joinToString(", ")
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.knows_redo_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppBarChart(values = oldestFirst.map { it.ratePct?.toDouble() }, description = spoken)
            Row(modifier = Modifier.fillMaxWidth()) {
                oldestFirst.firstOrNull()?.let { first ->
                    Text(
                        text = humanDay(first.weekStart),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
                oldestFirst.lastOrNull()?.let { last ->
                    Text(
                        text = humanDay(last.weekStart),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** The habits as a swipe deck: right True, left Not true, up skips to the back. */
@Composable
private fun HabitDeck(
    habits: List<HabitRow>,
    onAnswer: (HabitRow, OwnerAnswer) -> Unit,
    onSkip: (HabitRow) -> Unit,
    onDontUse: (HabitRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    val stamps = DeckStamps(
        right = stringResource(R.string.memory_answer_true),
        left = stringResource(R.string.memory_answer_not_true),
        up = stringResource(R.string.memory_answer_skip),
    )
    AppCardDeck(
        cards = habits,
        key = { it.memoryId },
        stamps = { stamps },
        onSwipe = { habit, swipe ->
            when (swipe) {
                DeckSwipe.Right -> onAnswer(habit, OwnerAnswer.TRUE)
                DeckSwipe.Left -> onAnswer(habit, OwnerAnswer.NOT_TRUE)
                DeckSwipe.Up -> onSkip(habit)
            }
        },
        modifier = modifier,
    ) { habit ->
        HabitCard(
            habit = habit,
            left = habits.size,
            onAnswer = { onAnswer(habit, it) },
            onDontUse = { onDontUse(habit) },
        )
    }
}

@Composable
private fun HabitCard(habit: HabitRow, left: Int, onAnswer: (OwnerAnswer) -> Unit, onDontUse: () -> Unit) {
    AppCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = pluralStringResource(R.plurals.knows_habits_left, left, left),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // The habit's sentence carries its own count ("8 of 10, Oct-Nov").
            Text(habit.text, style = MaterialTheme.typography.titleLarge)
            Text(
                text = stringResource(R.string.memory_deck_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppQuietButton(onClick = onDontUse) { Text(stringResource(R.string.knows_habit_dont_use)) }
                AppSecondaryButton(onClick = { onAnswer(OwnerAnswer.NOT_TRUE) }) {
                    Text(stringResource(R.string.memory_answer_not_true))
                }
                AppPrimaryButton(onClick = { onAnswer(OwnerAnswer.TRUE) }) {
                    Text(stringResource(R.string.memory_answer_true))
                }
            }
        }
    }
}

/** Every habit answered on this visit. */
@Composable
private fun HabitsDone(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppCheck(checked = true, onCheckedChange = null)
        Text(
            text = stringResource(R.string.knows_habit_noted),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The self-model exactly as every reply carries it, and when it changes. */
@Composable
private fun SelfModelCard(text: String?, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = text ?: stringResource(R.string.knows_self_model_empty),
                style = MaterialTheme.typography.bodyLarge,
                color = if (text == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.knows_self_model_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LessonCard(lesson: Lesson, onDelete: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(lesson.text, style = MaterialTheme.typography.bodyLarge)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.knows_lesson_seen, lesson.count),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                AppQuietButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
            }
        }
    }
}

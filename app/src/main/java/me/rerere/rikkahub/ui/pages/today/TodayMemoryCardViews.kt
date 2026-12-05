package me.rerere.rikkahub.ui.pages.today

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Analytics01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Moon02
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.data.ai.memory.belief.CheckCard
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion
import me.rerere.rikkahub.data.ai.memory.surprise.LastNightCard
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardDeck
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.DeckStamps
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Memory plan Batch 2 - the Today memory cards, right under the status chips: Check this and
 * Which is true? as a swipe deck (their buttons stay, for TalkBack and reduced motion), a short
 * "Noted" once one is answered, then Last night, each with its own "Fewer of these?", and the
 * weekly card to "How well Axon knows you". [onDepends] opens a new chat with the given text;
 * [onAnswered] tells the page an answer was given (it shows "Noted").
 */
internal fun LazyListScope.memoryCards(
    cards: MemoryCards,
    askFewer: Set<String>,
    vm: TodayVM,
    noted: Boolean,
    onAnswered: () -> Unit,
    onOpenKnowsYou: () -> Unit,
    onDepends: (String) -> Unit,
) {
    val deck = todayDeckCards(cards)
    if (deck.isNotEmpty()) {
        item(key = "memory-deck") {
            TodayMemoryDeck(
                deck = deck,
                vm = vm,
                onAnswered = onAnswered,
                onDepends = onDepends,
                modifier = appItemMotion(),
            )
        }
    }
    if (noted) {
        item(key = "memory-noted") { NotedLine(modifier = appItemMotion()) }
    }
    if (cards.check != null) fewer(ProactiveFeedback.CHECK_THIS, askFewer, vm)
    if (cards.sayDo != null) fewer(ProactiveFeedback.SAY_DO, askFewer, vm)
    cards.lastNight?.let { card ->
        item(key = "memory-last-night") {
            LastNightCardView(
                card = card,
                onDismiss = vm::dismissLastNight,
                onSeeAll = onOpenKnowsYou,
                modifier = appItemMotion(),
            )
        }
        fewer(ProactiveFeedback.LAST_NIGHT, askFewer, vm)
    }
    if (cards.knowsLink) {
        item(key = "memory-knows-link") {
            KnowsLinkCard(onOpen = onOpenKnowsYou, modifier = appItemMotion())
        }
    }
}

private fun LazyListScope.fewer(source: String, askFewer: Set<String>, vm: TodayVM) {
    if (source in askFewer) {
        item(key = "fewer-$source") {
            FewerRow(onDecide = { vm.decideFewer(source, it) }, modifier = appItemMotion())
        }
    }
}

/** The swipe deck: the same VM answers as the cards' buttons. */
@Composable
private fun TodayMemoryDeck(
    deck: List<TodayDeckCard>,
    vm: TodayVM,
    onAnswered: () -> Unit,
    onDepends: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val checkStamps = DeckStamps(
        right = stringResource(R.string.memory_answer_true),
        left = stringResource(R.string.memory_answer_not_true),
        up = stringResource(R.string.memory_answer_skip),
    )
    val sayDoStamps = DeckStamps(
        right = stringResource(R.string.today_saydo_pick_did),
        left = stringResource(R.string.today_saydo_pick_said),
    )
    AppCardDeck(
        cards = deck,
        key = { it.key },
        stamps = { card ->
            when (card) {
                is TodayDeckCard.Check -> checkStamps
                is TodayDeckCard.SayDo -> sayDoStamps
            }
        },
        onSwipe = { card, swipe ->
            when (card) {
                is TodayDeckCard.Check -> vm.answerCheck(card.card, checkAnswerFor(swipe))
                is TodayDeckCard.SayDo -> sayDoChoiceFor(swipe)?.let { vm.answerSayDo(card.question, it) }
            }
            onAnswered()
        },
        modifier = modifier,
    ) { card ->
        when (card) {
            is TodayDeckCard.Check -> CheckThisCard(
                card = card.card,
                onAnswer = {
                    vm.answerCheck(card.card, it)
                    onAnswered()
                },
            )

            is TodayDeckCard.SayDo -> {
                val question = card.question
                val prefill = stringResource(R.string.today_saydo_depends_prefill, question.said, question.did)
                SayDoCard(
                    question = question,
                    onChoice = {
                        vm.answerSayDo(question, it)
                        onAnswered()
                    },
                    onDepends = {
                        vm.answerSayDo(question, SayDoChoice.DEPENDS)
                        onAnswered()
                        onDepends(prefill)
                    },
                )
            }
        }
    }
}

/** A small coloured kicker over a Today card, so Check this, Which is true? and Last night differ at a glance. */
@Composable
internal fun TodayKicker(text: String, icon: ImageVector, tint: Pair<Color, Color>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(tint.first)
            .padding(start = 8.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint.second, modifier = Modifier.size(14.dp))
        Text(
            text = text.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
            color = tint.second,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CheckThisCard(card: CheckCard, onAnswer: (OwnerAnswer) -> Unit) {
    AppCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TodayKicker(
                text = stringResource(R.string.today_check_title),
                icon = HugeIcons.Sparkles,
                tint = MaterialTheme.appSurfaces.iconTint(0),
            )
            // The statement itself is the hero: his memory, in the serif.
            Text(card.question, style = MaterialTheme.typography.titleLarge)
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
                AppQuietButton(onClick = { onAnswer(OwnerAnswer.SKIP) }) { Text(stringResource(R.string.memory_answer_skip)) }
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

@Composable
private fun SayDoCard(question: SayDoQuestion, onChoice: (SayDoChoice) -> Unit, onDepends: () -> Unit) {
    AppCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TodayKicker(
                text = stringResource(R.string.today_saydo_title),
                icon = HugeIcons.Analytics01,
                tint = MaterialTheme.appSurfaces.iconTint(2),
            )
            Text(stringResource(R.string.today_saydo_said, question.said), style = MaterialTheme.typography.bodyLarge)
            // The habit's sentence carries its own count ("8 of 10, Oct-Nov").
            Text(stringResource(R.string.today_saydo_did, question.did), style = MaterialTheme.typography.bodyLarge)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AppQuietButton(onClick = { onChoice(SayDoChoice.DONT_ASK) }) { Text(stringResource(R.string.today_saydo_dont_ask)) }
                AppQuietButton(onClick = onDepends) { Text(stringResource(R.string.today_saydo_depends)) }
                AppSecondaryButton(onClick = { onChoice(SayDoChoice.SAID) }) {
                    Text(stringResource(R.string.today_saydo_pick_said))
                }
                AppPrimaryButton(onClick = { onChoice(SayDoChoice.DID) }) {
                    Text(stringResource(R.string.today_saydo_pick_did))
                }
            }
        }
    }
}

/** "Noted" with a filled check, after an answer; it folds away with the list. */
@Composable
private fun NotedLine(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        AppCheck(checked = true, onCheckedChange = null)
        Text(
            text = stringResource(R.string.knows_habit_noted),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LastNightCardView(card: LastNightCard, onDismiss: () -> Unit, onSeeAll: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TodayKicker(
                text = stringResource(R.string.today_last_night_title),
                icon = HugeIcons.Moon02,
                tint = MaterialTheme.appSurfaces.iconTint(4),
            )
            Text(
                text = stringResource(R.string.today_last_night_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            card.misses.take(TodayMemoryCards.LAST_NIGHT_LINES).forEach { miss ->
                Text(
                    text = stringResource(R.string.today_last_night_line, miss),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                AppQuietButton(onClick = onSeeAll) { Text(stringResource(R.string.today_see_all)) }
                AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.today_last_night_ok)) }
            }
        }
    }
}

/** The weekly way into "How well Axon knows you": a card, not a floating link. */
@Composable
private fun KnowsLinkCard(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val tint = MaterialTheme.appSurfaces.iconTint(6)
    AppCard(modifier = modifier.fillMaxWidth(), onClick = onOpen, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                imageVector = HugeIcons.Analytics01,
                contentDescription = null,
                tint = tint.second,
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(tint.first)
                    .padding(7.dp),
            )
            Text(
                text = stringResource(R.string.today_knows_link),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

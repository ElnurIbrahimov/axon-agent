package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.service.PANEL_MAX_MODELS
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * SOTA plan 6.1 + 11 - the panel sheet: up to three configured models answer the same
 * questions side by side. Follow-ups keep the thread: each model's own prior answers ride
 * along (condensed above), so the panel is a conversation, not a one-shot comparison.
 */
@Composable
fun PanelSheet(
    state: ChatVM.PanelState,
    onFollowUp: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var followUp by remember { mutableStateOf("") }
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_panel_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                // Condensed history: earlier rounds stay visible above the current answers.
                state.turns.dropLast(1).forEach { turn ->
                    Text(
                        text = turn.question.take(140),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    turn.answers.forEach { answer ->
                        val text = answer.text ?: return@forEach
                        Text(
                            text = "${answer.model}: ${text.take(160)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.chat_panel_prompt, state.prompt.take(140)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.loading) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        LoadingIndicator()
                    }
                }
                state.answers.forEach { answer ->
                    // The sheet is card-coloured: raised tiles, not cards on a card.
                    AppCard(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.appSurfaces.raised,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(12.dp),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = answer.model,
                                style = MaterialTheme.typography.labelLarge,
                                // Small text: the accent text colour reads where primary would not.
                                color = MaterialTheme.appSurfaces.onAccentContainer,
                            )
                            if (answer.text != null) {
                                // Formatted like a reply: ** and ``` no longer show as raw marks.
                                SelectionContainer {
                                    me.rerere.rikkahub.ui.components.richtext.MarkdownBlock(
                                        content = answer.text,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            } else {
                                Text(
                                    text = stringResource(R.string.chat_panel_error, answer.error.orEmpty()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
            // SOTA 11 - follow-up input; disabled while a round is in flight.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            ) {
                AppTextField(
                    value = followUp,
                    onValueChange = { followUp = it },
                    placeholder = { Text(stringResource(R.string.chat_panel_follow_up)) },
                    modifier = Modifier.weight(1f),
                    maxLines = 3,
                )
                IconButton(
                    onClick = {
                        onFollowUp(followUp.trim())
                        followUp = ""
                    },
                    enabled = followUp.isNotBlank() && !state.loading,
                ) {
                    Icon(
                        imageVector = HugeIcons.ArrowUp02,
                        contentDescription = stringResource(R.string.chat_panel_send),
                    )
                }
            }
        }
    }
}

/**
 * Before the panel runs: the question and which models answer it (each costs one reply). The
 * brain icon used to fire straight away with models chosen for the owner.
 */
@Composable
fun PanelConfirmSheet(
    choices: ChatVM.PanelChoices,
    onAsk: (List<Uuid>) -> Unit,
    onDismiss: () -> Unit,
) {
    var picked by remember(choices) { mutableStateOf(choices.picked) }
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = stringResource(R.string.chat_panel_action), style = MaterialTheme.typography.titleMedium)
            Text(
                text = choices.prompt.take(200),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                choices.models.forEach { model ->
                    val checked = model.id in picked
                    val enabled = checked || picked.size < PANEL_MAX_MODELS
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                enabled = enabled,
                                role = Role.Checkbox,
                                onValueChange = { picked = if (it) picked + model.id else picked - model.id },
                            )
                            .padding(vertical = 2.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                        Text(
                            text = me.rerere.rikkahub.ui.components.message.tools.prettyModelName(model.displayName, model.modelId),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.chat_panel_pick_hint, PANEL_MAX_MODELS),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AppSecondaryButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                AppPrimaryButton(
                    onClick = { onAsk(choices.models.filter { it.id in picked }.map { it.id }) },
                    enabled = picked.isNotEmpty(),
                ) { Text(stringResource(R.string.chat_panel_ask)) }
            }
        }
    }
}

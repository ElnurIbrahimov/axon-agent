package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Wrench01
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.ai.STYLE_DIRECTIVE_MAX_CHARS
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.heroAnimation
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.appSurfaces

@Composable
fun AssistantDetailPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    // Style editor state + the locally derived hint for this assistant
    // (in-memory window; recomputed per visit).
    var styleEdit by remember { mutableStateOf<String?>(null) }
    val derivedStyle = remember(assistant.id) {
        me.rerere.rikkahub.data.ai.StyleTracker.shared.directiveFor(assistant.id.toString())
    }

    AppPage(
        title = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
    ) { padding ->
        val styleTitle = stringResource(R.string.assistant_page_style)
        val styleSubtitle = assistant.styleDirective?.takeIf { it.isNotBlank() }
            ?: derivedStyle
            ?: stringResource(R.string.assistant_page_style_empty)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                AssistantHeader(
                    assistant = assistant,
                    modifier = Modifier.padding(vertical = 16.dp)
                )
            }

            item {
                AppCardGroup {
                    row(
                        title = R.string.assistant_page_tab_basic,
                        subtitle = R.string.assistant_detail_basic_desc,
                        icon = HugeIcons.Settings03,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantBasic(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_prompt,
                        subtitle = R.string.assistant_detail_prompt_desc,
                        icon = HugeIcons.Message02,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantPrompt(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_extensions,
                        subtitle = R.string.assistant_detail_extensions_desc,
                        icon = HugeIcons.Puzzle,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantInjections(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_memory,
                        subtitle = R.string.assistant_detail_memory_desc,
                        icon = HugeIcons.Brain02,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantMemory(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_companion,
                        subtitle = R.string.assistant_detail_companion_desc,
                        icon = HugeIcons.InLove,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantCompanion(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_request,
                        subtitle = R.string.assistant_detail_request_desc,
                        icon = HugeIcons.Code,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantRequest(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_mcp,
                        subtitle = R.string.assistant_detail_mcp_desc,
                        icon = HugeIcons.Wrench01,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantMcp(id)) },
                    )
                    row(
                        title = R.string.assistant_page_tab_local_tools,
                        subtitle = R.string.assistant_detail_local_tools_desc,
                        icon = HugeIcons.BookOpen01,
                        tint = 4,
                        onClick = { navController.navigate(Screen.AssistantLocalTool(id)) },
                    )
                    // Style mirroring: derived locally from the user's recent
                    // messages; edit to override, Reset returns to the derived hint.
                    row(
                        title = styleTitle,
                        subtitle = styleSubtitle,
                        icon = HugeIcons.PencilEdit01,
                        tint = 4,
                        onClick = { styleEdit = assistant.styleDirective ?: derivedStyle.orEmpty() },
                    )
                }
            }
        }
    }

    // Style editor: manual text wins; Reset clears back to the derived hint.
    styleEdit?.let { draft ->
        AlertDialog(
            onDismissRequest = { styleEdit = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.assistant_page_style)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextField(
                        value = draft,
                        onValueChange = { styleEdit = it.take(STYLE_DIRECTIVE_MAX_CHARS) },
                        minLines = 3,
                        maxLines = 8,
                        supportingText = { Text("${draft.length} / $STYLE_DIRECTIVE_MAX_CHARS") },
                    )
                    Text(
                        text = stringResource(R.string.assistant_page_style_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // Reset only clears the box; nothing is lost until Save.
                    if (draft.isNotEmpty()) {
                        AppQuietButton(onClick = { styleEdit = "" }) {
                            Text(stringResource(R.string.assistant_page_style_reset))
                        }
                    }
                }
            },
            confirmButton = {
                AppPrimaryButton(onClick = {
                    vm.update(assistant.copy(styleDirective = draft.ifBlank { null }))
                    styleEdit = null
                }) {
                    Text(stringResource(R.string.assistant_page_save))
                }
            },
            // Cancel sits where Cancel is expected; it used to be Reset, which wiped the style at once.
            dismissButton = {
                AppQuietButton(onClick = { styleEdit = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun AssistantHeader(
    assistant: Assistant,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        UIAvatar(
            value = assistant.avatar,
            name = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
            onUpdate = null,
            modifier = Modifier
                .size(100.dp)
                .heroAnimation("assistant_${assistant.id}")
        )

        Text(
            text = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (assistant.systemPrompt.isNotBlank()) {
            Text(
                text = assistant.systemPrompt.take(100) + if (assistant.systemPrompt.length > 100) "..." else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

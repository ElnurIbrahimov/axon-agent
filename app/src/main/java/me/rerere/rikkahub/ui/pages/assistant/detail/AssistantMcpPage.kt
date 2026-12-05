package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ai.McpPicker
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantMcpPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val mcpServerConfigs by vm.mcpServerConfigs.collectAsStateWithLifecycle()

    AppPage(title = stringResource(R.string.assistant_page_tab_mcp)) { padding ->
        McpPicker(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(bottom = 16.dp),
            assistant = assistant,
            servers = mcpServerConfigs,
            // Transform-based (McpPicker writes go through the atomic
            // updateAssistant path now).
            onUpdateAssistant = { transform -> vm.updateAssistant(transform) }
        )
    }
}

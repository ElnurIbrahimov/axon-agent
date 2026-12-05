package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Developer
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.isNotConfigured
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
fun SettingPage(vm: SettingVM = koinViewModel()) {
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    SettingsHome(
        assistantName = settings.getCurrentAssistant().name
            .ifBlank { stringResource(R.string.assistant_page_default_assistant) },
        modelName = settings.getCurrentChatModel()?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) },
        needsProvider = settings.isNotConfigured(),
        developerMode = settings.developerMode,
        alerts = rememberSettingsAlerts(settings),
        onNavigate = { navController.navigate(it) },
        // The card names getCurrentAssistant(), which falls back when assistantId is stale; open that one.
        onOpenAssistant = { navController.navigate(Screen.AssistantDetail(id = settings.getCurrentAssistant().id.toString())) },
    )
}

/** The settings home: search, the current assistant, then the eight groups of SettingsTree. */
@Composable
internal fun SettingsHome(
    assistantName: String,
    modelName: String?,
    needsProvider: Boolean,
    developerMode: Boolean,
    onNavigate: (Screen) -> Unit,
    onOpenAssistant: () -> Unit,
    /** Pages that need a look (see rememberSettingsAlerts); their groups say so. */
    alerts: Map<Screen, String> = emptyMap(),
) {
    AppPage(
        title = stringResource(R.string.settings),
        actions = {
            if (developerMode) {
                IconButton(onClick = { onNavigate(Screen.Developer) }) {
                    Icon(HugeIcons.Developer, stringResource(R.string.accessibility_developer_options))
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("search") { SettingsSearchBar(onClick = { onNavigate(Screen.SettingsSearch) }) }
            if (needsProvider) {
                item("provider") { ProviderConfigWarningCard(onConfigure = { onNavigate(Screen.SettingProvider) }) }
            }
            item("assistant") {
                AssistantCard(
                    name = assistantName,
                    model = modelName,
                    onOpen = onOpenAssistant,
                    onAll = { onNavigate(Screen.Assistant) },
                )
            }
            item("groups") {
                // A group with a page that needs a look says so on the home.
                val needsLook = stringResource(R.string.settings_alert_group)
                AppCardGroup {
                    SettingsTree.forEach { group ->
                        val alert = group.rows.any { row -> row.route != null && row.route in alerts }
                        row(
                            title = group.titleRes,
                            subtitle = group.summaryRes,
                            icon = group.icon,
                            tint = group.tint,
                            status = if (alert) needsLook else null,
                            onClick = { onNavigate(Screen.SettingGroup(group.id.name)) },
                            alert = alert,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSearchBar(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(HugeIcons.Search01, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = stringResource(R.string.settings_search_placeholder),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The current assistant and its model (tap to open it), with "All assistants" under a hairline. */
@Composable
private fun AssistantCard(name: String, model: String?, onOpen: () -> Unit, onAll: () -> Unit) {
    val surfaces = MaterialTheme.appSurfaces
    AppCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(surfaces.accentContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(HugeIcons.LookTop, contentDescription = null, tint = surfaces.onAccentContainer, modifier = Modifier.size(20.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (model != null) {
                    Text(
                        text = model,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider(thickness = Dp.Hairline, color = surfaces.hairline)
        AppQuietButton(
            onClick = onAll,
            modifier = Modifier
                .align(Alignment.End)
                .padding(horizontal = 8.dp),
        ) {
            Text(stringResource(R.string.settings_all_assistants))
        }
    }
}

@Composable
private fun ProviderConfigWarningCard(onConfigure: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    AppCard(color = colors.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(HugeIcons.Alert01, contentDescription = null, tint = colors.onErrorContainer)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.setting_page_config_api_title), style = MaterialTheme.typography.titleSmall, color = colors.onErrorContainer)
                Text(stringResource(R.string.setting_page_config_api_desc), style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
            }
        }
        AppPrimaryButton(onClick = onConfigure, modifier = Modifier.align(Alignment.End).padding(top = 8.dp)) {
            Text(stringResource(R.string.setting_page_config))
        }
    }
}

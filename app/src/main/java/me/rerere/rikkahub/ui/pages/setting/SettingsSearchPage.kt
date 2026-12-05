package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
fun SettingsSearchPage(vm: SettingVM = koinViewModel()) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val resources = androidx.compose.ui.platform.LocalResources.current
    // The index generated from SettingsTree, plus one pseudo-entry per configured provider.
    val entries = remember(settings.developerMode, settings.providers) {
        settingsSearchIndex(settings.developerMode) + providerSearchEntries(settings.providers) +
            settingsRowEntries(settings.developerMode)
    }
    val filtered = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            entries
        } else {
            entries.filter { entry ->
                context.getString(entry.titleRes).contains(q, ignoreCase = true) ||
                    entry.titleText?.contains(q, ignoreCase = true) == true ||
                    entry.descriptionRes?.let { context.getString(it).contains(q, ignoreCase = true) } == true ||
                    context.getString(entry.groupRes).contains(q, ignoreCase = true) ||
                    entry.extraTerms.any { it.contains(q, ignoreCase = true) }
            }
        }
    }

    AppPage(title = stringResource(R.string.settings_search_page_title)) { padding ->
        // The column takes only the top of the padding: the result list keeps the sides and
        // the bottom inside, where the card shadow has room and the last rows clear the keyboard.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding.only(top = true))
        ) {
            AppTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(padding.only(start = true, end = true))
                    .padding(vertical = 8.dp)
                    .focusRequester(focusRequester),
                placeholder = { Text(stringResource(R.string.settings_search_placeholder)) },
                shape = RoundedCornerShape(50),
                singleLine = true,
            )

            Box(modifier = Modifier.weight(1f)) {
                if (filtered.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding.only(start = true, end = true, bottom = true)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.settings_search_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = padding.only(start = true, end = true, bottom = true) +
                            PaddingValues(vertical = 8.dp),
                    ) {
                        item {
                            AppCardGroup {
                                filtered.forEach { entry ->
                                    item(
                                        onClick = {
                                            entry.highlightRes?.let {
                                                me.rerere.rikkahub.ui.components.ui.SettingsHighlight.request(resources.getString(it))
                                            }
                                            navController.navigate(entry.route)
                                        },
                                        overlineContent = { Text(stringResource(entry.groupRes)) },
                                        headlineContent = {
                                            Text(entry.titleText ?: stringResource(entry.titleRes))
                                        },
                                        supportingContent = entry.descriptionRes?.let { desc ->
                                            { Text(stringResource(desc)) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

package me.rerere.rikkahub.ui.pages.developer

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FileScript
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.ai.logging.AILogging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AiLogLevel
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.utils.minus
import org.koin.androidx.compose.koinViewModel

@Composable
fun DeveloperPage(vm: DeveloperVM = koinViewModel()) {
    val pager = rememberPagerState { 1 }
    val scope = rememberCoroutineScope()
    AppPage(
        title = stringResource(R.string.accessibility_developer_options),
        bottomBar = {
            BottomAppBar {
                NavigationBarItem(
                    selected = pager.currentPage == 0,
                    onClick = { scope.launch { pager.animateScrollToPage(0) } },
                    label = {
                        Text(text = "Developer")
                    },
                    icon = {
                        Icon(HugeIcons.FileScript, null)
                    }
                )
            }
        }
    ) { padding ->
        // The pager clips its pages, so it takes the page padding without the 16dp margin (side
        // insets only) and each page keeps its own margin, where the card shadows have room.
        HorizontalPager(
            state = pager,
            modifier = Modifier.padding(padding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding))
        ) { page ->
            when (page) {
                0 -> {
                    LoggingPaging(vm = vm)
                }
            }
        }
    }
}

@Composable
fun LoggingPaging(vm: DeveloperVM) {
    val logs by vm.logs.collectAsStateWithLifecycle()
    val level by vm.logLevel.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = AppPageDefaults.HorizontalPadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(1) {
            AppCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "AI Log Level")
                    AiLogLevel.entries.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = level == item,
                                onClick = { vm.setLogLevel(item) },
                            )
                            Text(text = item.name.lowercase().replaceFirstChar { it.uppercase() })
                        }
                    }
                }
            }
        }
        items(logs) { log ->
            when (log) {
                is AILogging.Generation -> {
                    AppCard(contentPadding = PaddingValues(12.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // The entry itself is a redacted summary
                            // (AILogging.generation never stores the request, keys or message
                            // bodies), so rendering it cannot leak credentials into a
                            // screenshot or bug report. Keep the render bounded for the ring.
                            Text(
                                text = log.summaryText().take(2000),
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

package me.rerere.rikkahub.ui.pages.share.handler

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.pickableAssistants
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.openSharedInChat
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun ShareHandlerPage(text: String, images: List<String> = emptyList()) {
    val vm: ShareHandlerVM = koinViewModel(parameters = { parametersOf(text) })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    var choosing by remember { mutableStateOf(false) }
    val openIn: (kotlin.uuid.Uuid) -> Unit = { assistantId ->
        scope.launch {
            vm.updateAssistant(assistantId)
            // In this page's place: Back from the chat goes where he was, not to this picker.
            openSharedInChat(
                navigator = navController,
                initText = vm.shareText,
                initFiles = images.map { it.toUri() },
            )
        }
    }
    // AppPage carries the back arrow: this screen is pushed from a share intent.
    AppPage(title = stringResource(R.string.share_handler_page_title)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                AppCard {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = vm.shareText,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )

                        // A batch share previews as a strip (first few) with
                        // an honest count for the rest.
                        if (images.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                images.take(3).forEach { image ->
                                    AsyncImage(
                                        model = image,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(96.dp),
                                    )
                                }
                                if (images.size > 3) {
                                    Text(
                                        text = "+${images.size - 3}",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // The current assistant is the default target; the full list is a tap away.
            val current = settings.getCurrentAssistant()
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppPrimaryButton(
                        onClick = { openIn(current.id) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                R.string.share_handler_open_in,
                                current.name.ifEmpty { stringResource(R.string.assistant_page_default_assistant) },
                            ),
                        )
                    }
                    if (settings.pickableAssistants().size > 1) {
                        AppQuietButton(onClick = { choosing = !choosing }) {
                            Text(stringResource(R.string.share_handler_change_assistant))
                        }
                    }
                }
            }

            // Crew members are not shared to: they work for their lead.
            if (choosing) items(settings.pickableAssistants().filter { it.id != current.id }, key = { it.id }) { assistant ->
                AppCard(
                    onClick = { openIn(assistant.id) },
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Text(
                                text = assistant.name.ifEmpty {
                                    stringResource(R.string.assistant_page_default_assistant)
                                },
                                maxLines = 1
                            )
                        },
                    )
                }
            }
        }
    }
}

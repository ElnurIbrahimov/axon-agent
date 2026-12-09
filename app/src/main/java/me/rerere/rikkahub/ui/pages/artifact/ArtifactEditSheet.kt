package me.rerere.rikkahub.ui.pages.artifact

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.artifact.RevisionCheck
import me.rerere.rikkahub.data.artifact.buildEditPrompt
import me.rerere.rikkahub.data.artifact.extractRevisedDocument
import me.rerere.rikkahub.data.artifact.lineDiff
import me.rerere.rikkahub.data.artifact.validateRevision
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject

private sealed interface EditState {
    data object Idle : EditState
    data object Working : EditState
    data class Review(val revised: String, val added: Int, val removed: Int) : EditState
    data class Failed(val message: String) : EditState
}

/**
 * Edit with AI: the selected part of an artifact (or the whole of it) changes as asked. The
 * owner sees how many lines change and keeps it as a new version or discards it; the earlier
 * version stays in the artifact's history.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ArtifactEditSheet(artifactId: String, selection: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settingsStore = koinInject<SettingsStore>()
    val providerManager = koinInject<ProviderManager>()
    val repository = koinInject<ArtifactRepository>()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    var instruction by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<EditState>(EditState.Idle) }
    var job by remember { mutableStateOf<Job?>(null) }
    var artifact by remember { mutableStateOf<ArtifactEntity?>(null) }

    val noModel = stringResource(R.string.artifact_edit_no_model)
    val failedText = stringResource(R.string.artifact_edit_failed)
    val checkTexts = mapOf(
        RevisionCheck.Empty to stringResource(R.string.artifact_edit_check_empty),
        RevisionCheck.Unchanged to stringResource(R.string.artifact_edit_check_unchanged),
        RevisionCheck.KindChanged to stringResource(R.string.artifact_edit_check_kind),
        RevisionCheck.TooLong to stringResource(R.string.artifact_edit_check_long),
        RevisionCheck.Truncated to stringResource(R.string.artifact_edit_check_truncated),
    )

    fun run() {
        job = scope.launch {
            state = EditState.Working
            try {
                val current = artifact ?: repository.getById(artifactId)
                if (current == null) {
                    state = EditState.Failed(failedText)
                    return@launch
                }
                artifact = current
                val settings = settingsStore.settingsFlow.value
                val model = settings.getCurrentChatModel()
                val provider = model?.findProvider(settings.providers)
                if (model == null || provider == null) {
                    state = EditState.Failed(noModel)
                    return@launch
                }
                val prompt = buildEditPrompt(current.kind, current.content, selection.takeIf { it.isNotBlank() }, instruction)
                val reply = withContext(Dispatchers.IO) {
                    providerManager.getProviderByType(provider).generateBackgroundText(
                        source = "artifact_edit",
                        providerSetting = provider,
                        messages = listOf(UIMessage.user(prompt)),
                        params = TextGenerationParams(model = model),
                        userStarted = true,
                    ).message.toText()
                }
                val revised = extractRevisedDocument(reply)
                val check = validateRevision(current.kind, current.content, revised)
                state = if (check == RevisionCheck.Ok) {
                    val (added, removed) = lineDiff(current.content, revised)
                    EditState.Review(revised, added, removed)
                } else {
                    EditState.Failed(checkTexts[check] ?: failedText)
                }
            } catch (e: CancellationException) {
                state = EditState.Idle
                throw e
            } catch (e: Exception) {
                Log.w("ArtifactEdit", "edit failed", e)
                state = EditState.Failed(e.message?.takeIf { it.isNotBlank() } ?: failedText)
            }
        }
    }

    AppBottomSheet(
        onDismissRequest = {
            job?.cancel()
            onDismiss()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.artifact_edit_title), style = MaterialTheme.typography.titleLarge)
            // Exactly what the model is asked to change.
            Text(
                text = if (selection.isBlank()) {
                    stringResource(R.string.artifact_edit_whole)
                } else {
                    stringResource(R.string.artifact_edit_selected, selection.trim())
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.appSurfaces.raised)
                    .padding(12.dp),
            )
            when (val current = state) {
                EditState.Idle, is EditState.Failed -> {
                    AppTextField(
                        value = instruction,
                        onValueChange = { instruction = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.artifact_edit_hint)) },
                        minLines = 2,
                        maxLines = 5,
                    )
                    if (current is EditState.Failed) {
                        Text(current.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Spacer(Modifier.weight(1f))
                        AppPrimaryButton(onClick = { run() }, enabled = instruction.isNotBlank()) {
                            Text(stringResource(R.string.artifact_edit_go))
                        }
                    }
                }

                EditState.Working -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.artifact_edit_working), modifier = Modifier.weight(1f))
                    AppQuietButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.cancel)) }
                }

                is EditState.Review -> {
                    Text(
                        stringResource(R.string.artifact_edit_review, current.added, current.removed),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(Modifier.weight(1f))
                        AppQuietButton(onClick = { state = EditState.Idle }) {
                            Text(stringResource(R.string.artifact_edit_discard))
                        }
                        AppPrimaryButton(onClick = {
                            scope.launch {
                                val saved = artifact?.let { repository.saveRevision(it.id, current.revised) }
                                onDismiss()
                                if (saved != null) {
                                    // The new version replaces the one on screen; the old one
                                    // stays in the artifact's history.
                                    navController.popBackStack()
                                    openArtifactViewer(context, navController, saved.id, saved.kind, saved.content)
                                }
                            }
                        }) {
                            Text(stringResource(R.string.artifact_edit_keep))
                        }
                    }
                }
            }
        }
    }
}

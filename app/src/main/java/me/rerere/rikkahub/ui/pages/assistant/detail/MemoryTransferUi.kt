package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderManager
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.importPieces
import me.rerere.rikkahub.data.ai.memory.importPrompt
import me.rerere.rikkahub.data.ai.memory.memoriesMarkdown
import me.rerere.rikkahub.data.ai.memory.parseExtractionOps
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import java.time.LocalDate

/**
 * M7h - the memory page's Export (a Markdown file) and Import (pasted notes read by the extractor;
 * nothing is saved until the owner ticks it). Shown as two top-bar buttons.
 */
@Composable
fun MemoryTransferActions(scopeId: String, title: String, settings: Settings) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val repo: MemoryRepository = koinInject()
    val providers: ProviderManager = koinInject()
    val exportFailed = stringResource(R.string.memory_export_failed)
    val exported = stringResource(R.string.memory_export_done)
    var importing by remember { mutableStateOf(false) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { writeExport(context, uri, memoriesMarkdown(repo.getMemoriesOfAssistant(scopeId), title, LocalDate.now())) }
                    .onFailure { android.util.Log.w("MemoryTransfer", "memory export failed", it) }
                    .isSuccess
            }
            toaster.show(if (ok) exported else exportFailed, type = if (ok) ToastType.Success else ToastType.Error)
        }
    }
    IconButton(onClick = { save.launch("memories-${LocalDate.now()}.md") }) {
        Icon(HugeIcons.Download01, contentDescription = stringResource(R.string.memory_export))
    }
    IconButton(onClick = { importing = true }) {
        Icon(HugeIcons.Upload02, contentDescription = stringResource(R.string.memory_import))
    }
    if (importing) {
        ImportMemoriesDialog(
            onDismiss = { importing = false },
            read = { text ->
                withContext(Dispatchers.IO) {
                    importPieces(text).flatMap { piece ->
                        runCatching { completeViaProvider(providers, settings, importPrompt(piece), fast = true, maxTokens = 2_048, userStarted = true) }
                            .onFailure { android.util.Log.w("MemoryTransfer", "import piece failed", it) }
                            .getOrNull()
                            ?.let(::parseExtractionOps)
                            .orEmpty()
                            .filterIsInstance<MemoryOp.Add>()
                    }.distinctBy { it.content.lowercase() }
                }
            },
            save = { picked ->
                withContext(Dispatchers.IO) {
                    runCatching {
                        applyMemoryOps(picked, emptySet(), scopeId, sourceConversationId = IMPORT_SOURCE, repo = repo, journal = null).added.size
                    }.onFailure { android.util.Log.w("MemoryTransfer", "import save failed", it) }.getOrDefault(0)
                }
            },
        )
    }
}

/** Writes [text] to [uri]; a provider that gives no stream is a failure, not a silent no-op. */
private fun writeExport(context: android.content.Context, uri: android.net.Uri, text: String) {
    val stream = context.contentResolver.openOutputStream(uri) ?: error("no output stream for $uri")
    stream.use { it.write(text.toByteArray()) }
}

/** Where imported memories say they came from (no chat). */
private const val IMPORT_SOURCE = "import"

@Composable
private fun ImportMemoriesDialog(
    onDismiss: () -> Unit,
    read: suspend (String) -> List<MemoryOp.Add>,
    save: suspend (List<MemoryOp.Add>) -> Int,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var proposed by remember { mutableStateOf<List<MemoryOp.Add>?>(null) }
    var picked by remember { mutableStateOf(setOf<Int>()) }
    val savedLabel = stringResource(R.string.memory_import_saved)
    val noneLabel = stringResource(R.string.memory_import_none)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        title = { Text(stringResource(R.string.memory_import)) },
        text = {
            val list = proposed
            if (list == null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.memory_import_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AppTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp), enabled = !busy)
                }
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(list) { index, op ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = index in picked, onCheckedChange = { picked = if (it) picked + index else picked - index })
                            Text(op.content, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            val list = proposed
            if (list == null) {
                AppPrimaryButton(
                    onClick = {
                        busy = true
                        scope.launch {
                            val found = read(text)
                            busy = false
                            if (found.isEmpty()) toaster.show(noneLabel, type = ToastType.Warning)
                            proposed = found
                            picked = found.indices.toSet()
                        }
                    },
                    enabled = !busy && text.isNotBlank(),
                ) { Text(stringResource(if (busy) R.string.memory_import_reading else R.string.memory_import_read)) }
            } else {
                AppPrimaryButton(
                    onClick = {
                        busy = true
                        scope.launch {
                            val count = save(list.filterIndexed { i, _ -> i in picked })
                            busy = false
                            toaster.show(savedLabel.format(count), type = ToastType.Success)
                            onDismiss()
                        }
                    },
                    enabled = !busy && picked.isNotEmpty(),
                ) { Text(stringResource(R.string.memory_import_save, picked.size)) }
            }
        },
        dismissButton = { AppQuietButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
    )
}

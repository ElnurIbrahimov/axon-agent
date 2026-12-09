package me.rerere.rikkahub.ui.pages.research

import androidx.compose.material3.LoadingIndicator
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import com.dokar.sonner.ToastType
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.LocalChatFonts
import me.rerere.rikkahub.ui.theme.messageTextStyle
import me.rerere.rikkahub.ui.theme.rememberChatFonts
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.research.SecondOpinion
import me.rerere.rikkahub.data.ai.research.claimsVerified
import me.rerere.rikkahub.data.ai.research.completeViaProvider
import me.rerere.rikkahub.data.ai.research.portableReport
import me.rerere.rikkahub.data.ai.research.reportSections
import me.rerere.rikkahub.data.ai.research.secondOpinion
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.message.CitationSheet
import me.rerere.rikkahub.ui.components.message.CitationSource
import me.rerere.rikkahub.ui.components.message.toCitationSource
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.utils.minus
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Research upgrade R3.5 - a finished report on its own screen: contents, the report with its
 * citations, the sources it rests on, the claims-verified count, export (Markdown file, PDF via
 * the print dialog, share) and a second opinion from another model.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResearchReportPage(runId: String) {
    val dao: ResearchRunDao = koinInject()
    // R9 - null until the database answers, then the row or a known "no such report".
    val loaded by remember(runId) { dao.observe(runId).map { LoadedRun(it) } }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val resources = androidx.compose.ui.platform.LocalResources.current
    val documentRenderer: me.rerere.rikkahub.data.documents.DocumentRenderer = koinInject()
    val exportFailed = stringResource(R.string.research_export_failed)
    val citationUnavailable = stringResource(R.string.chat_citation_unavailable)
    val row = loaded?.row
    val sources = remember(row?.sourcesJson) { row?.let(::researchSourcesOf).orEmpty() }
    val report = row?.reportMd.orEmpty()
    val question = row?.question.orEmpty()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var citation by remember { mutableStateOf<CitationSource?>(null) }
    citation?.let { CitationSheet(source = it, onDismissRequest = { citation = null }) }
    var exportMenu by remember { mutableStateOf(false) }
    val saveMarkdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = portableReport(question, report, sources)
        // Off the main thread; a provider that gives no stream is a failed save, not a silent one.
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = context.contentResolver.openOutputStream(uri) ?: error("no output stream for $uri")
                    stream.use { it.write(text.toByteArray()) }
                }.onFailure { android.util.Log.w("ResearchReportPage", "markdown export failed", it) }.isSuccess
            }
            if (!saved) toaster.show(exportFailed, type = ToastType.Error)
        }
    }

    AppPage(
        title = question,
        actions = {
            IconButton(
                enabled = report.isNotBlank(),
                onClick = { shareResearchReport(context, question, portableReport(question, report, sources)) },
            ) {
                Icon(HugeIcons.Share01, contentDescription = stringResource(R.string.share))
            }
            Box {
                IconButton(enabled = report.isNotBlank(), onClick = { exportMenu = true }) {
                    Icon(HugeIcons.Download01, contentDescription = stringResource(R.string.research_export))
                }
                AppDropdownMenu(expanded = exportMenu, onDismissRequest = { exportMenu = false }) {
                    AppMenuItem(
                        text = { Text(stringResource(R.string.research_export_markdown)) },
                        onClick = {
                            exportMenu = false
                            saveMarkdown.launch(exportFileName(question) + ".md")
                        },
                    )
                    AppMenuItem(
                        text = { Text(stringResource(R.string.research_export_pdf)) },
                        onClick = {
                            exportMenu = false
                            // The document engine makes the PDF (print theme, math, tables; no network) and
                            // saves it in Documents/Axon, then it opens; no print dialog.
                            scope.launch {
                                val saved = try {
                                    me.rerere.rikkahub.data.documents.saveMarkdownAsPdf(
                                        context,
                                        documentRenderer,
                                        exportFileName(question),
                                        portableReport(question, report, sources),
                                    )
                                } catch (e: me.rerere.rikkahub.data.documents.DocEngineException) {
                                    android.util.Log.w("ResearchReportPage", "PDF export failed: ${e.code}", e)
                                    null
                                } catch (e: java.io.IOException) {
                                    android.util.Log.w("ResearchReportPage", "PDF export not saved", e)
                                    null
                                }
                                if (saved == null) {
                                    toaster.show(exportFailed, type = ToastType.Error)
                                } else {
                                    toaster.show(resources.getString(R.string.saved_pdf_to, java.io.File(saved.path).name), type = ToastType.Success)
                                    me.rerere.rikkahub.data.documents.openSavedDocument(context, saved)
                                }
                            }
                        },
                    )
                }
            }
        },
    ) { padding ->
        if (loaded == null) {
            SkeletonList(modifier = Modifier.padding(padding))
            return@AppPage
        }
        if (row == null) {
            EmptyState(
                icon = HugeIcons.GlobalSearch,
                text = stringResource(R.string.research_report_not_found),
                modifier = Modifier.padding(padding),
            )
            return@AppPage
        }
        // The tab row spans the page and the two lists keep their own 16dp margin, so the column
        // takes the page padding less that margin. The lists take the bottom inset inside, so
        // their last item scrolls clear of the navigation bar.
        val insets = padding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding)
        val listPadding = PaddingValues(16.dp) + padding.only(bottom = true)
        Column(modifier = Modifier.fillMaxSize().padding(insets.only(start = true, top = true, end = true))) {
            val claims = remember(report) { claimsVerified(report) }
            // The large title holds one line, so a long question is shown in full here.
            Text(
                text = question,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp),
            )
            Text(
                text = buildString {
                    append(stringResource(R.string.tool_ui_research_summary, sources.size, researchStatusLabel(row.status)))
                    claims?.let { (verified, checked) ->
                        append(" · ")
                        append(stringResource(R.string.tool_ui_research_claims, verified, checked))
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            AppTabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text(stringResource(R.string.research_report_tab)) })
                Tab(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    text = { Text(stringResource(R.string.research_sources_tab, sources.size)) },
                )
            }
            if (tab == 0) {
                ReportTab(
                    report = report,
                    sources = sources,
                    contentPadding = listPadding,
                    onCitation = { id ->
                        val source = sources.firstOrNull { it.id == id }
                        if (source != null) {
                            citation = source.toCitationSource()
                        } else {
                            toaster.show(citationUnavailable, type = ToastType.Warning)
                        }
                    },
                )
            } else {
                SourcesTab(sources = sources, contentPadding = listPadding, onOpen = { citation = it.toCitationSource() })
            }
        }
    }
}

@Composable
private fun ReportTab(
    report: String,
    sources: List<ResearchSource>,
    contentPadding: PaddingValues,
    onCitation: (String) -> Unit,
) {
    val sections = remember(report) { reportSections(report) }
    val headings = sections.withIndex().filter { it.value.title != null }
    val showContents = headings.size > 1
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // R9 - the report reads like a chat reply: the reply font at its reading size and line height.
    val display = LocalSettings.current.displaySetting
    val readingStyle = (LocalChatFonts.current ?: rememberChatFonts(display))
        .messageTextStyle(MaterialTheme.typography.bodyMedium, isUser = false, fontSizeRatio = display.fontSizeRatio)
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showContents) {
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    headings.forEach { (index, section) ->
                        AppQuietButton(onClick = { scope.launch { listState.animateScrollToItem(index + 1) } }) {
                            Text(section.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        sections.forEach { section ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    section.title?.let {
                        Text(text = it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    if (section.body.isNotBlank()) {
                        MarkdownBlock(
                            content = section.body,
                            modifier = Modifier.fillMaxWidth(),
                            style = readingStyle,
                            onClickCitation = onCitation,
                        )
                    }
                }
            }
        }
        if (report.isNotBlank()) {
            item { SecondOpinionCard(report = report, sources = sources) }
        }
    }
}

@Composable
private fun SourcesTab(sources: List<ResearchSource>, contentPadding: PaddingValues, onOpen: (ResearchSource) -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(sources) { index, source ->
            AppCard(onClick = { onOpen(source) }, contentPadding = PaddingValues(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "${index + 1}", style = MaterialTheme.typography.labelLarge)
                    Favicon(url = source.url, modifier = Modifier.size(20.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = source.title.ifBlank { source.domain },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = listOfNotNull(source.domain, source.publishedDate, researchReadNote(source)).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** Another model checks each cited sentence against the quotes its sources kept. */
@Composable
private fun SecondOpinionCard(report: String, sources: List<ResearchSource>) {
    val settingsStore: SettingsStore = koinInject()
    val providerManager: ProviderManager = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var modelId by remember { mutableStateOf<Uuid?>(null) }
    var running by remember { mutableStateOf(false) }
    var opinion by remember { mutableStateOf<SecondOpinion?>(null) }
    var failed by remember { mutableStateOf(false) }
    AppCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = stringResource(R.string.research_verify_title), style = MaterialTheme.typography.titleSmall)
            Text(
                text = stringResource(R.string.research_verify_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ModelSelector(modelId = modelId, providers = settings.providers, type = ModelType.CHAT) { model ->
                    if (running) return@ModelSelector
                    modelId = model.id
                    running = true
                    failed = false
                    opinion = null
                    scope.launch {
                        val result = runCatching {
                            secondOpinion(report, sources) { prompt ->
                                completeViaProvider(providerManager, settings, prompt, fast = false, maxTokens = VERIFY_MAX_TOKENS, preferredModelId = model.id, userStarted = true)
                            }
                        }.getOrNull()
                        opinion = result
                        failed = result == null
                        running = false
                    }
                }
                if (running) LoadingIndicator(modifier = Modifier.size(20.dp))
            }
            opinion?.let { result ->
                Text(
                    text = stringResource(R.string.research_verify_result, result.supported, result.checked),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (result.unchecked > 0) {
                    Text(
                        text = stringResource(R.string.research_verify_unchecked, result.unchecked),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                result.partial.forEach {
                    Text(text = stringResource(R.string.research_verify_partial, it), style = MaterialTheme.typography.bodySmall)
                }
                result.unsupported.forEach {
                    Text(
                        text = stringResource(R.string.research_verify_unsupported, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (failed) {
                Text(
                    text = stringResource(R.string.research_verify_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/** A file name from the question: letters, digits and dashes, at most 60 characters. */
internal fun exportFileName(question: String): String =
    question.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').take(60).trimEnd('-').ifBlank { "research-report" }

private const val VERIFY_MAX_TOKENS = 8_192

/** R9 - a run row once the database has answered: [row] null means there is no such report. */
private class LoadedRun(val row: ResearchRunEntity?)

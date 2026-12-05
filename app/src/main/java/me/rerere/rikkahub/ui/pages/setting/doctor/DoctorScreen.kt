package me.rerere.rikkahub.ui.pages.setting.doctor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppSnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.ExtendColors
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton

@Composable
fun DoctorScreen(vm: DoctorViewModel = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val severityCounts = remember(state.results) {
        mapOf(
            Severity.FAIL to state.results.count { it.severity == Severity.FAIL },
            Severity.WARN to state.results.count { it.severity == Severity.WARN },
            Severity.OK to state.results.count { it.severity == Severity.OK },
            Severity.INFO to state.results.count { it.severity == Severity.INFO },
        )
    }

    AppPage(
        title = stringResource(R.string.setting_row_diagnose_fix),
        snackbarHost = { AppSnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Summary card — counts + actions. Always-rendered so the layout doesn't jump
            // when running starts/stops; the "Run again" button shows a spinner inline.
            item(key = "summary") {
                SummaryCard(
                    counts = severityCounts,
                    running = state.running,
                    onRunAgain = { vm.runAll() },
                    onCopyReport = {
                        copyToClipboard(ctx, vm.buildReport())
                        scope.launch {
                            snackbar.showSnackbar(ctx.getString(R.string.setting_page_doctor_report_copied))
                        }
                    },
                    onExportBundle = {
                        scope.launch {
                            runCatching { vm.buildBundle() }
                                .mapCatching { file ->
                                    androidx.core.content.FileProvider.getUriForFile(
                                        ctx,
                                        "${ctx.packageName}.fileprovider",
                                        file,
                                    )
                                }
                                .onSuccess { uri -> shareDoctorBundle(ctx, uri) }
                                .onFailure { t ->
                                    snackbar.showSnackbar(
                                        ctx.getString(
                                            R.string.setting_page_doctor_export_failed,
                                            t.message ?: t::class.simpleName.orEmpty(),
                                        )
                                    )
                                }
                        }
                    },
                )
            }

            // One AppCardGroup per category — matches the rest of the Settings UI exactly.
            DoctorCategory.entries.forEach { category ->
                val rows = state.results.filter { it.category == category }
                if (rows.isEmpty()) return@forEach
                item("group-${category.name}") {
                    AppCardGroup(title = stringResource(category.displayNameRes)) {
                        for (check in rows) {
                            item(
                                // The dot sits on the title's first line in every row (as a
                                // leading slot it centred on two-line rows and topped longer ones).
                                headlineContent = {
                                    Row(verticalAlignment = Alignment.Top) {
                                        Box(modifier = Modifier.padding(top = 7.dp, end = 12.dp)) {
                                            SeverityDot(check.severity)
                                        }
                                        Text(check.label)
                                    }
                                },
                                supportingContent = {
                                    // Under the text, so the title keeps the full width.
                                    Column(
                                        modifier = Modifier.padding(start = 22.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                    Text(
                                        check.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    val fix = check.fix
                                    if (fix != null) FixButton(
                                        fix = fix,
                                        onAutoFix = { f ->
                                            scope.launch {
                                                val res = vm.applyAutoFix(f)
                                                snackbar.showSnackbar(res.message)
                                            }
                                        },
                                        onOpenIntent = { intent ->
                                            runCatching {
                                                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                                ctx.startActivity(intent)
                                            }.onFailure {
                                                scope.launch {
                                                    snackbar.showSnackbar(
                                                        ctx.getString(R.string.doctor_could_not_open, "${it.message ?: it::class.simpleName}")
                                                    )
                                                }
                                            }
                                        },
                                        onOpenAppRoute = { key -> nav.navigate(routeFor(key)) },
                                    )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Shares the diagnostic bundle via the system chooser. FileProvider grants read access
 * through FLAG_GRANT_READ_URI_PERMISSION.
 */
private fun shareDoctorBundle(context: Context, uri: android.net.Uri) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        android.content.Intent.createChooser(
            intent,
            context.getString(R.string.chat_page_export_share_via),
        )
    )
}

@Composable
private fun SummaryCard(
    counts: Map<Severity, Int>,
    running: Boolean,
    onRunAgain: () -> Unit,
    onCopyReport: () -> Unit,
    onExportBundle: () -> Unit,
) {
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // Four equal columns, so the counts line up whatever their width.
            Row(modifier = Modifier.fillMaxWidth()) {
                CountPill(stringResource(R.string.doctor_pill_failures), counts[Severity.FAIL] ?: 0, Severity.FAIL, Modifier.weight(1f))
                CountPill(stringResource(R.string.doctor_pill_warnings), counts[Severity.WARN] ?: 0, Severity.WARN, Modifier.weight(1f))
                CountPill(stringResource(R.string.doctor_pill_ok), counts[Severity.OK] ?: 0, Severity.OK, Modifier.weight(1f))
                CountPill(stringResource(R.string.doctor_pill_info), counts[Severity.INFO] ?: 0, Severity.INFO, Modifier.weight(1f))
            }
            // Two equal buttons over a full-width one: every button edge lines up.
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppPrimaryButton(
                    onClick = onRunAgain,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                ) {
                    if (running) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(16.dp)
                                .padding(end = 0.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Text(
                            stringResource(R.string.setting_page_doctor_running),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    } else {
                        Text(stringResource(R.string.setting_page_doctor_run_again))
                    }
                }
                AppSecondaryButton(onClick = onCopyReport, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.setting_page_doctor_copy_report))
                }
            }
            // Full-width so a third action never overflows the summary row on narrow screens.
            AppSecondaryButton(
                onClick = onExportBundle,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.setting_page_doctor_export_bundle))
            }
        }
    }
}

@Composable
private fun CountPill(label: String, count: Int, severity: Severity, modifier: Modifier = Modifier) {
    val color = severityColor(severity)
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            count.toString(),
            color = color,
            style = MaterialTheme.typography.titleLarge,
        )
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun SeverityDot(severity: Severity) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .background(severityColor(severity), CircleShape),
    )
}

@Composable
private fun FixButton(
    fix: FixAction,
    onAutoFix: (FixAction.AutoFix) -> Unit,
    onOpenIntent: (android.content.Intent) -> Unit,
    onOpenAppRoute: (AppRouteKey) -> Unit,
) {
    val (label, click) = when (fix) {
        is FixAction.AutoFix -> fix.label to { onAutoFix(fix) }
        is FixAction.OpenIntent -> fix.label to { onOpenIntent(fix.intent) }
        is FixAction.OpenAppRoute -> fix.label to { onOpenAppRoute(fix.routeKey) }
    }
    AppSecondaryButton(
        onClick = click,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun severityColor(severity: Severity): Color =
    severityColor(severity, MaterialTheme.colorScheme, MaterialTheme.extendColors)

/**
 * Each severity's colour, from the theme: green for OK (in Clay, primary and error are both
 * terracotta-red), the tertiary amber for warnings, the neutral secondary text colour for info
 * and error for failures. They colour the summary counts, so each reads as text on the card.
 */
internal fun severityColor(severity: Severity, scheme: ColorScheme, extend: ExtendColors): Color = when (severity) {
    Severity.OK -> extend.green8
    Severity.INFO -> scheme.onSurfaceVariant
    Severity.WARN -> scheme.tertiary
    Severity.FAIL -> scheme.error
}

private fun routeFor(key: AppRouteKey): Screen = when (key) {
    AppRouteKey.SettingTelegram -> Screen.SettingTelegram
    AppRouteKey.SettingScheduledJobs -> Screen.SettingScheduledJobs
    AppRouteKey.SettingAgentActivity -> Screen.SettingAgentActivity
    AppRouteKey.SettingWorkflows -> Screen.SettingWorkflows
    AppRouteKey.SettingPermissions -> Screen.SettingPermissions
    AppRouteKey.SettingProvider -> Screen.SettingProvider
    AppRouteKey.Assistant -> Screen.Assistant
    AppRouteKey.SettingShizuku -> Screen.SettingShizuku
    AppRouteKey.SettingSubAgents -> Screen.SettingSubAgents
    AppRouteKey.SettingMcp -> Screen.SettingMcp
    AppRouteKey.Skills -> Screen.Skills
    AppRouteKey.SettingTermux -> Screen.SettingTermux
}

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(ctx.getString(R.string.doctor_clipboard_label), text))
}

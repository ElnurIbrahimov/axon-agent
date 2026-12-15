package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Bookshelf01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppRowIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.SourceSerif
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.plus

/** The licence text the credit dialog links to. */
private const val AGPL_URL = "https://www.gnu.org/licenses/agpl-3.0.html"

/**
 * Whether the Debug page may open: its unlabelled buttons point the chat model at nothing, crash
 * the app and fill the database, so a release build opens it in developer mode only.
 */
internal fun debugPageAllowed(developerMode: Boolean, debugBuild: Boolean = BuildConfig.DEBUG): Boolean =
    developerMode || debugBuild

/**
 * The Debug route, however it was reached (a restored stack included): [content] when
 * [debugPageAllowed], else [onRefused] once. While [settings] are still the pre-load placeholder
 * the answer is not known yet, so it waits: a restored Debug page in developer mode used to close
 * itself on the placeholder's developerMode = false.
 */
@Composable
internal fun DebugPageGate(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    debugBuild: Boolean = BuildConfig.DEBUG,
    onRefused: () -> Unit,
    content: @Composable () -> Unit,
) {
    when {
        debugPageAllowed(settings.developerMode, debugBuild) -> content()
        !settings.init -> androidx.compose.runtime.LaunchedEffect(Unit) { onRefused() }
    }
}

/**
 * About: the Axon Agent wordmark and mark, what it is, the build, who made it, and the three
 * things worth opening from here (licence and credit, request logs, Diagnose & fix). A long
 * press on the version opens Debug, in a debug build or in developer mode only.
 */
@Composable
fun SettingAboutPage(debugBuild: Boolean = BuildConfig.DEBUG) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val debugOpens = debugPageAllowed(LocalSettings.current.developerMode, debugBuild)
    var showLicence by remember { mutableStateOf(false) }

    AppConfirmDialog(
        show = showLicence,
        title = stringResource(R.string.about_page_license),
        confirmText = stringResource(R.string.about_page_read_licence),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showLicence = false
            context.openUrl(AGPL_URL)
        },
        onDismiss = { showLicence = false },
        text = { Text(stringResource(R.string.about_page_licence_body)) },
    )

    AppPage(title = stringResource(R.string.setting_page_about)) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AxonMark(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.displaySmall.copy(fontFamily = SourceSerif),
                    )
                    Text(
                        text = stringResource(R.string.about_page_tagline),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    )
                    Text(
                        text = stringResource(R.string.about_page_made_by),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item {
                // Free-form rows: the version row keeps its long-press into Debug, which a
                // kit row has no slot for; the system row matches it in the same card.
                AppCardGroup {
                    item(
                        modifier = Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = { if (debugOpens) navController.navigate(Screen.Debug) },
                        ),
                        leadingContent = { AppRowIcon(icon = HugeIcons.Code, tint = 7) },
                        supportingContent = {
                            Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GIT_SHA}")
                        },
                        headlineContent = { Text(stringResource(R.string.about_page_version)) },
                    )
                    item(
                        leadingContent = { AppRowIcon(icon = HugeIcons.SmartPhone01, tint = 7) },
                        supportingContent = {
                            Text("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE} / SDK ${android.os.Build.VERSION.SDK_INT}")
                        },
                        headlineContent = { Text(stringResource(R.string.about_page_system)) },
                    )
                }
            }

            item {
                val licenceTitle = stringResource(R.string.about_page_license)
                val licenceSubtitle = stringResource(R.string.about_page_licence_subtitle)
                val logsTitle = stringResource(R.string.setting_page_request_logs)
                val logsSubtitle = stringResource(R.string.setting_page_request_logs_desc)
                val doctorTitle = stringResource(R.string.setting_row_diagnose_fix)
                val doctorSubtitle = stringResource(R.string.setting_page_doctor_desc)
                AppCardGroup {
                    row(
                        title = licenceTitle,
                        subtitle = licenceSubtitle,
                        icon = HugeIcons.File02,
                        tint = 7,
                        onClick = { showLicence = true },
                    )
                    row(
                        title = logsTitle,
                        subtitle = logsSubtitle,
                        icon = HugeIcons.Bookshelf01,
                        tint = 7,
                        onClick = { navController.navigate(Screen.Log) },
                    )
                    row(
                        title = doctorTitle,
                        subtitle = doctorSubtitle,
                        icon = HugeIcons.Wrench01,
                        tint = 7,
                        onClick = { navController.navigate(Screen.SettingDoctor) },
                    )
                }
            }
        }
    }
}

/**
 * The Axon mark: a neuron in line - a cell body, three dendrites and the long axon ending in
 * a terminal node, all in one stroke weight, in the theme's terracotta.
 */
@Composable
internal fun AxonMark(color: Color, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.accessibility_app_logo)
    Canvas(modifier = modifier.semantics { contentDescription = description }) {
        val stroke = size.minDimension * 0.085f
        val body = Offset(size.width * 0.34f, size.height * 0.40f)
        val radius = size.minDimension * 0.14f
        drawCircle(color = color, radius = radius, center = body, style = Stroke(width = stroke))
        fun fromEdge(tip: Offset): Offset {
            val d = tip - body
            return body + d / d.getDistance() * radius
        }
        listOf(
            Offset(size.width * 0.10f, size.height * 0.16f),
            Offset(size.width * 0.06f, size.height * 0.52f),
            Offset(size.width * 0.30f, size.height * 0.06f),
        ).forEach { tip ->
            drawLine(color = color, start = fromEdge(tip), end = tip, strokeWidth = stroke, cap = StrokeCap.Round)
        }
        val end = Offset(size.width * 0.84f, size.height * 0.84f)
        drawLine(color = color, start = fromEdge(end), end = end, strokeWidth = stroke, cap = StrokeCap.Round)
        drawCircle(color = color, radius = radius * 0.62f, center = end)
        val branchEnd = Offset(size.width * 0.92f, size.height * 0.56f)
        drawLine(
            color = color,
            start = Offset(size.width * 0.62f, size.height * 0.64f),
            end = branchEnd,
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawCircle(color = color, radius = radius * 0.42f, center = branchEnd)
    }
}

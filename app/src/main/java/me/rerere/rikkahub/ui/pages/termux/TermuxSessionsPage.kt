package me.rerere.rikkahub.ui.pages.termux

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Console
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.TermuxSessionControl
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.appSurfaces
import java.text.DateFormat
import java.util.Date
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton

/** The assistant's open Termux terminal sessions; tap one to watch it live. */
@Composable
fun TermuxSessionsPage() {
    val context = LocalContext.current
    val navController = LocalNavController.current
    var sessions by remember { mutableStateOf<List<TermuxSessionControl.Session>?>(null) }
    LaunchedEffect(Unit) {
        // Records of sessions that ended unseen are settled first.
        me.rerere.rikkahub.data.ai.exec.ExecJobs.store?.let {
            me.rerere.rikkahub.data.ai.tools.local.TermuxReconciler.reconcile(context, it)
        }
        while (true) {
            sessions = TermuxSessionControl.list(context)
            delay(3_000)
        }
    }
    AppPage(title = stringResource(R.string.termux_sessions_title)) { padding ->
        val list = sessions
        if (list != null && list.isEmpty()) {
            EmptyState(
                icon = HugeIcons.Console,
                text = stringResource(R.string.termux_sessions_empty),
                modifier = Modifier.padding(padding),
            )
            return@AppPage
        }
        // The padding sits inside the scroll, so the content scrolls under the bars.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(vertical = 8.dp),
        ) {
            AppCardGroup {
                list.orEmpty().forEach { session ->
                    item(
                        onClick = { navController.navigate(Screen.TermuxSession(session.name)) },
                        headlineContent = { Text(session.name, fontFamily = JetbrainsMono) },
                        supportingContent = {
                            if (session.lastActivityEpochSecs > 0) {
                                Text(
                                    stringResource(
                                        R.string.termux_session_last_active,
                                        DateFormat.getTimeInstance(DateFormat.SHORT)
                                            .format(Date(session.lastActivityEpochSecs * 1000)),
                                    )
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * One session, live: its screen refreshes about once a second while this page is open. The user
 * can interrupt what runs (Ctrl+C) or end the session; both are the user's own actions.
 */
@Composable
fun TermuxSessionPage(session: String) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    var view by remember { mutableStateOf<TermuxSessionControl.View?>(null) }
    var gone by remember { mutableStateOf(false) }
    var confirmEnd by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    LaunchedEffect(session) {
        while (true) {
            val next = TermuxSessionControl.capture(context, session)
            if (next == null) {
                gone = true
            } else {
                gone = false
                val follow = scroll.value >= scroll.maxValue - 8
                view = next
                if (follow) {
                    delay(16)
                    scroll.scrollTo(scroll.maxValue)
                }
            }
            delay(1_200)
        }
    }

    AppPage(title = session, compact = true) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // The bar holds one line, so what the session is doing sits right under it.
            val current = view
            Text(
                text = when {
                    gone -> stringResource(R.string.termux_session_gone)
                    current == null -> ""
                    current.dead && current.exitCode != null ->
                        stringResource(R.string.termux_session_exited, current.exitCode)
                    current.command != null -> stringResource(R.string.termux_session_running, current.command)
                    else -> stringResource(R.string.termux_session_running_plain)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.small)
                    .padding(10.dp),
            ) {
                Text(
                    text = view?.screen.orEmpty(),
                    fontFamily = JetbrainsMono,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    softWrap = false,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .horizontalScroll(rememberScrollState()),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                AppSecondaryButton(
                    enabled = !gone && view?.dead != true,
                    onClick = { scope.launch { TermuxSessionControl.interrupt(context, session) } },
                ) { Text(stringResource(R.string.termux_session_interrupt)) }
                AppSecondaryButton(
                    enabled = !gone,
                    onClick = { confirmEnd = true },
                ) { Text(stringResource(R.string.termux_session_end)) }
            }
        }
    }

    if (confirmEnd) {
        AlertDialog(
            onDismissRequest = { confirmEnd = false },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            text = { Text(stringResource(R.string.termux_session_end_confirm)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    confirmEnd = false
                    scope.launch {
                        TermuxSessionControl.kill(context, session)
                        navController.popBackStack()
                    }
                }) { Text(stringResource(R.string.termux_session_end)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { confirmEnd = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

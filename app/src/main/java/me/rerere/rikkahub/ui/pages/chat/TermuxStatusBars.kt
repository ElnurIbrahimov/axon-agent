package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid

/**
 * What lets Termux run in this chat without asking, in view while it holds: an "Allow for this
 * task" grant (with Revoke).
 */
@Composable
internal fun TermuxStatusBars(conversationId: Uuid) {
    // Auto-approve has no bar here any more (the owner asked): its switch in the composer's +
    // sheet shows whether it is on.
    ShellGrantBar(conversationId)
}

@Composable
internal fun ShellGrantBar(conversationId: Uuid) {
    val version by ToolApprovalAllowList.version.collectAsState()
    // A grant also runs out after idle time, which no event announces: re-read twice a minute.
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            tick++
        }
    }
    val live = remember(conversationId, version, tick) { ToolApprovalAllowList.hasLiveShellGrant(conversationId) }
    if (!live) return
    StatusBar(
        message = stringResource(R.string.termux_grant_bar),
        action = stringResource(R.string.termux_grant_revoke),
        onAction = { ToolApprovalAllowList.revokeShellGrants(conversationId) },
        warning = false,
    )
}

/**
 * While outside text read in this chat (a page, a message, a file or photo he sent) still makes
 * risky actions ask (ShellRisk.untrustedSourceInChat), the chat says so, with "I trust this chat"
 * ([onTrust]) to clear it from now on. The tap is offered only while no reply is being written
 * ([idle]). The check runs off the main thread and again whenever a message, a part, a mark or
 * [idle] changes, so the bar goes away right after the tap.
 */
@Composable
internal fun OutsideTextBar(messages: List<UIMessage>, idle: Boolean, onTrust: () -> Unit) {
    // Every tap's time, so a second tap that replaces a mark on the same message still re-checks.
    val marks = messages.flatMap { it.annotations }.filterIsInstance<UIMessageAnnotation.OutsideTextCleared>().map { it.atMs }
    val source by produceState<String?>(null, messages.size, messages.lastOrNull()?.parts?.size, marks, idle) {
        value = try {
            withContext(Dispatchers.Default) { ShellRisk.untrustedSourceInChat(messages) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            android.util.Log.w("OutsideTextBar", "outside-text check failed; no bar", e)
            null
        }
    }
    if (source == null) return
    StatusBar(
        message = stringResource(R.string.outside_text_chip),
        action = stringResource(R.string.outside_text_trust),
        onAction = onTrust,
        // Neutral, not red: after any web search it shows for the rest of the chat.
        warning = false,
        enabled = idle,
    )
}

@Composable
private fun StatusBar(message: String, action: String, onAction: () -> Unit, warning: Boolean, enabled: Boolean = true) {
    Surface(
        color = MaterialTheme.appSurfaces.card,
        contentColor = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .softShadow(MaterialTheme.shapes.medium),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            AppQuietButton(onClick = onAction, enabled = enabled, accent = true) {
                Text(action)
            }
        }
    }
}

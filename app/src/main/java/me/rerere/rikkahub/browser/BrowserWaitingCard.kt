package me.rerere.rikkahub.browser

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ChatService.ApprovalScope
import me.rerere.rikkahub.ui.components.message.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.components.message.PendingToolCard
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.OverlayChatLocals
import org.koin.compose.koinInject
import org.koin.java.KoinJavaComponent.getKoin

/** A chat and its calls that wait for his answer, in the order they were made. */
internal data class WaitingChat(val id: Uuid, val calls: List<UIMessagePart.Tool>)

/**
 * What waits for his answer on the in-app browser's screen. First comes the chat the page belongs
 * to: another chat may have opened its own page here since. When nothing waits there, it is the chat
 * that opened the screen ([conversationId]), which the small chat on this screen still talks to.
 */
@Composable
internal fun rememberWaitingOverPage(conversationId: Uuid?): WaitingChat? {
    val owner by BrowserController.foregroundOwner.collectAsStateWithLifecycle()
    val pageChat = remember(owner) { owner?.let { runCatching { Uuid.parse(it) }.getOrNull() } }
    val onPage = rememberWaitingIn(pageChat)
    val inOpener = rememberWaitingIn(conversationId.takeIf { it != pageChat })
    return onPage ?: inOpener
}

@Composable
private fun rememberWaitingIn(chat: Uuid?): WaitingChat? {
    if (chat == null) return null
    val chatService = koinInject<ChatService>()
    return key(chat) {
        val waiting by produceState<WaitingChat?>(null) {
            // A chat no screen holds is let go seconds after its turn ends; this one still waits.
            val session = chatService.addConversationReference(chat)
            try {
                // Android can bring this screen back after it ended the app: the chat is read again,
                // once a restore that is under way has put the database in place.
                bootRestoreGate.await()
                runCatching { chatService.ensureHydrated(chat) }
                    .onFailure { Log.w(TAG, "waiting chat $chat unreadable", it) }
                session.state.collect { conversation ->
                    value = conversation.currentMessages.flatMap { it.getTools() }.filter { it.isPending }
                        .takeIf { it.isNotEmpty() }?.let { WaitingChat(chat, it) }
                }
            } finally {
                chatService.releaseConversationReference(session)
            }
        }
        waiting
    }
}

/**
 * Stop on the browser's screen: [onStopAi] ends the task's time, and a call that waits here ends
 * too, the way Stop ends it in the chat. Left standing, its Allow would run with no time limit.
 */
@Composable
internal fun stopWithWaiting(waiting: WaitingChat?, onStopAi: () -> Unit): () -> Unit {
    val stops = rememberCoroutineScope()
    return {
        onStopAi()
        if (waiting != null) stops.launch { getKoin().get<ChatService>().stopGeneration(waiting.id) }
    }
}

/**
 * [waiting] on its card, over the page of the in-app browser. The chat with the card is behind this
 * screen, and leaving the screen closes the page a press is about, so its Allow came too late.
 */
@Composable
internal fun BrowserWaitingCard(waiting: WaitingChat?, modifier: Modifier = Modifier) {
    val settings by koinInject<SettingsStore>().settingsFlow.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // This screen has no navigator, toaster or settings of its own, and parts of the card read them.
    OverlayChatLocals {
        CompositionLocalProvider(LocalSettings provides settings) {
            WaitingCalls(waiting, modifier) { chat, call, approved, scope ->
                getKoin().get<ChatService>().answerToolApproval(
                    conversationId = chat,
                    toolCallId = call.toolCallId,
                    approved = approved,
                    scope = scope,
                    toolName = call.toolName,
                ).also { applied ->
                    // Answered elsewhere meanwhile (Telegram, a notice): it says so.
                    if (!applied) Toast.makeText(context, R.string.tool_approval_already_handled, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

/** His answer to a call of a chat; false when the call no longer waited. */
internal typealias OnWaitingAnswer = suspend (chat: Uuid, call: UIMessagePart.Tool, approved: Boolean, scope: ApprovalScope) -> Boolean

/**
 * The first of [waiting] that a card can answer, as the chat's own card without "Always"; the next
 * one follows once it is answered. A question is answered in the chat, so here one line says it waits.
 * When the last card has gone, a tap that was still meant for it does not reach the page.
 */
@Composable
internal fun WaitingCalls(
    waiting: WaitingChat?,
    modifier: Modifier = Modifier,
    onAnswer: OnWaitingAnswer,
) {
    val call = waiting?.calls?.firstOrNull { it.toolName != ASK_USER_TOOL_NAME }
    // Read only once the card is gone, so a card that moves draws nothing again.
    var cardAt by remember { mutableStateOf<Rect?>(null) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        // On its side the phone is too low for a page above a card: the card stands beside it.
        val beside = maxWidth >= SIDE_BY_SIDE_WIDTH && maxWidth > maxHeight
        val cardHeight = if (beside) maxHeight else maxOf(maxHeight * CARD_SHARE, minOf(maxHeight, CARD_MIN_HEIGHT))
        if (waiting?.calls.orEmpty().any { it.toolName == ASK_USER_TOOL_NAME }) {
            val line = stringResource(R.string.browser_question_waits)
            // At the top, clear of the card and of the button that opens the small chat.
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.medium,
                shadowElevation = 4.dp,
                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).semantics { paneTitle = line },
            ) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        val gone = if (call == null) cardAt else null
        if (waiting != null && call != null) {
            // A provider can give calls of two chats the same id.
            key(waiting.id, call.toolCallId) {
                WaitingCall(
                    call = call,
                    onAnswer = { approved, scope -> onAnswer(waiting.id, call, approved, scope) },
                    modifier = Modifier
                        .align(if (beside) Alignment.BottomEnd else Alignment.BottomCenter)
                        .heightIn(max = cardHeight)
                        .widthIn(max = if (beside) maxWidth / 2 else CARD_MAX_WIDTH)
                        .padding(8.dp)
                        .onGloballyPositioned { cardAt = it.boundsInParent() },
                )
            }
        } else if (gone != null) {
            LaunchedEffect(gone) {
                delay(TAP_AFTER_CARD_MS)
                cardAt = null
            }
            val at = with(LocalDensity.current) { DpRect(gone.left.toDp(), gone.top.toDp(), gone.right.toDp(), gone.bottom.toDp()) }
            Box(
                Modifier
                    .align(AbsoluteAlignment.TopLeft)
                    .absoluteOffset(at.left, at.top)
                    .size(at.width, at.height)
                    .pointerInput(Unit) {},
            )
        }
    }
}

@Composable
private fun WaitingCall(
    call: UIMessagePart.Tool,
    onAnswer: suspend (approved: Boolean, scope: ApprovalScope) -> Boolean,
    modifier: Modifier,
) {
    val answers = rememberCoroutineScope()
    var inFlight by remember { mutableStateOf(false) }
    // The card comes up where he may be tapping the page, or just tapped the card before it: a tap
    // in its first moment was not meant for it. It is dimmed for that long.
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(CARD_PAUSE_MS)
        ready = true
    }
    fun answer(approved: Boolean, scope: ApprovalScope) {
        if (!ready || inFlight) return
        inFlight = true
        answers.launch { if (!onAnswer(approved, scope)) inFlight = false }
    }

    val pane = stringResource(R.string.waiting_on_you_title)
    // The surface keeps a tap on the card from reaching the page under it.
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        shadowElevation = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag(BROWSER_WAITING_CARD)
            .semantics { paneTitle = pane },
    ) {
        Column(Modifier.alpha(if (ready) 1f else 0.6f).verticalScroll(rememberScrollState())) {
            PendingToolCard(
                renderer = remember(call.toolName) { ToolUIRegistry.resolve(call.toolName) },
                context = remember(call) {
                    ToolUIContext(tool = call, arguments = call.inputAsJson(), content = null, loading = false)
                },
                enabled = ready && !inFlight,
                onAllow = { scope -> answer(approved = true, scope = scope) },
                onDeny = { answer(approved = false, scope = ApprovalScope.Once) },
                offerAlways = false,
            )
        }
    }
}

private const val TAG = "BrowserWaitingCard"

internal const val BROWSER_WAITING_CARD = "browser_waiting_card"

/** How long a card that has just come up takes no answer. */
internal const val CARD_PAUSE_MS = 700L

/** How long the place of the last card swallows taps once it is gone. */
internal const val TAP_AFTER_CARD_MS = 500L

/** At most this share of the space over the page, so he still sees what the call is about. */
private const val CARD_SHARE = 0.6f

/** Room for a short card with its buttons, also with the keyboard up. */
private val CARD_MIN_HEIGHT = 240.dp
private val CARD_MAX_WIDTH = 560.dp

/** From this width on, a screen wider than it is high has room for the page beside the card. */
private val SIDE_BY_SIDE_WIDTH = 600.dp

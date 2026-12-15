package me.rerere.rikkahub.ui.components.message

import me.rerere.hugeicons.stroke.Link01
import androidx.compose.foundation.layout.FlowRow
import android.content.Intent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.IconButton
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlin.uuid.Uuid
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.ListTodo
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.ui.components.subagent.isSubAgentTeamCard
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.richtext.LocalStreamTail
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalChatFonts
import me.rerere.rikkahub.ui.theme.messageTextStyle
import me.rerere.rikkahub.ui.theme.AssistantBubbleShape
import me.rerere.rikkahub.ui.theme.UserBubbleShape
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.rememberChatFonts
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.urlDecode
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ChatMessage(
    node: MessageNode,
    // Tolerant default: a stale selectIndex falls back to the newest variant — the same
    // fallback MessageNode.currentMessage now applies — so header/status rendering never
    // crashes the list. Default args are evaluated before the body, hence the explicit
    // expression instead of relying on the getter here.
    displayMessage: UIMessage = node.messages.getOrNull(node.selectIndex)
        ?: node.messages.lastOrNull()
        ?: UIMessage.assistant(""),
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    // Whether a generation is running anywhere in this conversation, independent of
    // `loading` (which the caller narrows to this node being the last message) - see the
    // rerun-button gate in ChatMessageToolStep, which must not show while any generation
    // is in flight, not just one on this exact message.
    generationActive: Boolean = loading,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onRegenerateWithModel: ((Uuid?) -> Unit)? = null,
    onEdit: () -> Unit,
    onAskPanel: () -> Unit = {},
    /** Set only on the last reply: sends "Continue." so a stopped answer picks up where it left off. */
    onContinue: (() -> Unit)? = null,
    /** M7g - set only on the last reply: asks the assistant to really schedule the reminder it promised. */
    onScheduleIt: (() -> Unit)? = null,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    onRememberMessage: ((UIMessage) -> Unit)? = null,
    /**
     * The model of the reply before this one (null for the first, or when unknown). A reply from a
     * different model names it in one quiet line; the header names the current model otherwise.
     */
    previousModelId: Uuid? = null,
    /**
     * Told whether this message is complete on screen: its stream has ended and every text part has
     * revealed its last word (false while it streams or flushes). Reported on each change.
     */
    onRevealChange: ((complete: Boolean) -> Unit)? = null,
    /** Rooms: a held reply shown whole at its turn; its words type in at reading pace (A3). */
    typingIn: Boolean = false,
) {
    // node.selectIndex can be stale (e.g. after a branch/message was removed) or the
    // node can be empty; degrade to the last message, or render nothing, instead of
    // crashing with an IndexOutOfBoundsException.
    if (node.messages.isEmpty()) return
    val message = displayMessage
    val actionMessage = node.messages.getOrNull(node.selectIndex) ?: node.messages.last()
    // audit/rooms P4 - a silent wake has no content to render: one quiet chip, and none of the
    // bubble/action machinery below. An empty bubble with an action row would read as a bug,
    // and nothing in the actions applies to a turn that produced nothing.
    // A failure marker is the same shape with a different word; the
    // transcript must not report a 500 as "passed".
    if (RoomPass.isDropped(message)) {
        RoomPassChip(
            // A member he never named reads as "Default assistant"; a gone one as "An assistant".
            name = assistant?.let {
                me.rerere.rikkahub.room.RoomText.memberName(it.name, stringResource(R.string.assistant_page_default_assistant))
            }.orEmpty(),
            modifier = modifier.padding(start = 4.dp, top = 2.dp),
            failed = RoomPass.isFailure(message),
        )
        return
    }
    // SOTA round - memory transparency: ids of the memories this turn's prompt carried, and
    // the state that opens the one shared recall sheet (chip tap or "Why do you know that?").
    val recalledMemoryIds = remember(message.annotations) {
        message.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
            .flatMap { it.ids }
            .distinct()
    }
    // Per-row recall signals persisted on the same annotation.
    val recalledSignalCodes = remember(message.annotations) {
        message.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
            .flatMap { it.signals }
    }
    var showRecallSheet by remember { mutableStateOf(false) }
    val settings = LocalSettings.current.displaySetting
    val chatFonts = LocalChatFonts.current ?: rememberChatFonts(settings)
    val textStyle = chatFonts.messageTextStyle(
        base = LocalTextStyle.current,
        isUser = message.role == MessageRole.USER,
        fontSizeRatio = settings.fontSizeRatio,
    )
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    var showTraceSheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val previewScope = rememberCoroutineScope()
    // An older message keeps its buttons hidden until it is tapped (a hold still selects text).
    var actionsRevealed by rememberSaveable(message.id) { mutableStateOf(false) }
    val revealInteraction = remember { MutableInteractionSource() }
    val revealable = !lastMessage && node.messages.size <= 1 && !message.parts.isEmptyUIMessage()
    // The finish beat: each text part reports when its last word is on screen. The buttons, the
    // memory receipt and the list wait for all of them, not for the network.
    // Image stacks fan in only for a message arriving now, not for every stack of an old chat.
    val imagesFresh = remember(message.id) {
        imageStackFresh(
            createdAtMs = message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
            nowMs = System.currentTimeMillis(),
            streaming = loading,
        )
    }
    val revealParts = remember { androidx.compose.runtime.mutableStateMapOf<Int, Boolean>() }
    // Once complete it stays so until the next stream: a part that re-reports while it is first
    // drawn cannot make a settled message's buttons blink.
    val revealLatch = remember { booleanArrayOf(false) }
    if (loading) revealLatch[0] = false
    val revealComplete = (revealLatch[0] && !loading) || replyRevealComplete(loading, revealParts.values)
    if (revealComplete) revealLatch[0] = true
    val latestOnRevealChange by rememberUpdatedState(onRevealChange)
    LaunchedEffect(revealComplete, onRevealChange != null) { latestOnRevealChange?.invoke(revealComplete) }
    // Scrolled out of the list, nothing of it is still revealing (it comes back whole).
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { latestOnRevealChange?.invoke(true) }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (revealable) {
                    Modifier.clickable(
                        interactionSource = revealInteraction,
                        indication = null,
                        onClickLabel = stringResource(R.string.chat_message_show_actions),
                    ) { actionsRevealed = !actionsRevealed }
                } else {
                    Modifier
                }
            ),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // Calm messages: no avatar or model header unless switched on; a reply from a newly picked
        // model names it once. In a room the run row beside the gutter names the speaker.
        val inRoom = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current != null
        val modelChanged = message.role == MessageRole.ASSISTANT && modelChangeVisible(previousModelId, message.modelId)
        val headerVisible = messageHeaderVisible(
            role = message.role,
            inRoom = inRoom,
            showUserAvatar = settings.showUserAvatar,
            showModelIcon = settings.showModelIcon,
            showModelName = settings.showModelName,
            modelChanged = modelChanged,
        )
        if (!message.parts.isEmptyUIMessage() && headerVisible) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f),
                    modelChanged = modelChanged,
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        // Rooms: the owner's message says which agent it answered.
        val repliedPeer = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current?.let { roster ->
            message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>()
                .firstOrNull { it.reason == me.rerere.rikkahub.room.RoomProjection.REPLY_REASON && message.role == MessageRole.USER }
                ?.addressedBy
                ?.let { raw ->
                    try {
                        Uuid.parse(raw)
                    } catch (notAnId: IllegalArgumentException) {
                        null
                    }
                }
                ?.let { roster.peer(it) }
        }
        if (repliedPeer != null) me.rerere.rikkahub.ui.components.room.RoomReplyStub(repliedPeer)
        // Rooms: a whisper, or the answer to one, says who alone sees it.
        me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current?.let { roster ->
            me.rerere.rikkahub.room.RoomProjection.whisperFor(message, roster.hostId)?.let { roster.peer(it) }
        }?.let { me.rerere.rikkahub.ui.components.room.RoomWhisperStub(it) }
        val roomReactions = remember(message.annotations) {
            // A member's pass is kept for the members' history only: nothing to draw.
            message.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }
                .filter { it.kind != RoomPass.REACTION_KIND }
        }
        ProvideTextStyle(textStyle) {
            // Each version is a page: the arrows and a sideways swipe turn it. Only the version on
            // screen streams and reports its reveal; the one leaving is drawn as it was.
            val currentIndex = node.selectIndex.coerceIn(0, node.messages.lastIndex)
            ReplyVersionPages(
                index = currentIndex,
                count = node.messages.size,
                alignEnd = message.role == MessageRole.USER,
                animate = !generationActive,
                swipeEnabled = message.role == MessageRole.ASSISTANT && !generationActive && !inRoom,
                onTurn = { page -> onUpdate(node.copy(selectIndex = page)) },
            ) { page ->
                val current = page == currentIndex
                val shown = if (current) message else node.messages.getOrNull(page) ?: message
                MessagePartsBlock(
                    messageId = shown.id.toString(),
                    assistant = assistant,
                    role = shown.role,
                    parts = shown.parts,
                    annotations = shown.annotations,
                    loading = loading && current,
                    generationActive = generationActive,
                    model = model,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onRerunTool = onRerunTool,
                    onOpenMemories = if (current && recalledMemoryIds.isNotEmpty()) {
                        { showRecallSheet = true }
                    } else null,
                    revealParts = if (current) revealParts else null,
                    typingIn = typingIn && current,
                    imagesFresh = imagesFresh,
                )
            }
            // E1 - the notes the owner sent while this reply was written, as he wrote them.
            message.annotations.filterIsInstance<UIMessageAnnotation.Steer>().forEach { steer ->
                SteerNote(steer.text)
            }
            // Rooms (C2): "Vera changed their mind · was: …"; tap for what moved it.
            if (inRoom && message.role == MessageRole.ASSISTANT) {
                me.rerere.rikkahub.ui.components.room.RoomMindChangeMark(messageId = message.id)
            }
            // Rooms: "Rex agrees · independently", emoji from agents, the owner's heart.
            me.rerere.rikkahub.ui.components.room.RoomReactionRow(reactions = roomReactions, messageId = message.id)
            // Rooms: a reply that drew on what only its speaker remembers says so; tap for which.
            if (inRoom && message.role == MessageRole.ASSISTANT) {
                val privateRecall = remember(message.id, message.annotations) {
                    me.rerere.rikkahub.ui.components.room.roomPrivateRecallOf(message)
                }
                val recallPeer = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current?.peer(message.speakerId)
                if (privateRecall > 0 && recallPeer != null) {
                    me.rerere.rikkahub.ui.components.room.RoomMemoryChip(
                        peer = recallPeer,
                        count = privateRecall,
                        onClick = if (recalledMemoryIds.isNotEmpty()) {
                            { showRecallSheet = true }
                        } else {
                            null
                        },
                    )
                }
            }
            // Rooms: a team task's answer shows what backs it; an agent's proposal can be run.
            message.annotations.filterIsInstance<UIMessageAnnotation.TeamReport>().firstOrNull()?.let { report ->
                me.rerere.rikkahub.ui.components.room.TeamProofRow(report)
            }
            val splitRoster = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current
            message.annotations.filterIsInstance<UIMessageAnnotation.RoomSplit>().firstOrNull()?.let { split ->
                if (splitRoster != null) me.rerere.rikkahub.ui.components.room.SplitDecisionCard(message, split, splitRoster)
            }
            if (message.role == MessageRole.ASSISTANT && me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current != null) {
                val proposal = remember(message.parts) { me.rerere.rikkahub.room.RoomTaskFlow.proposalIn(message.toText()) }
                proposal?.let { me.rerere.rikkahub.ui.components.room.TeamProposalButton(goal = it) }
            }

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    // The translation block renders in a scope without the message
                    // citation resolver; its chips stay inert for now (the resolver
                    // covers the answer + research surfaces).
                    onClickCitation = {}
                )
            }
        }

        // Full-protocol follow-up (L2-F3): a capped turn used to render as an ordinary
        // finished reply. Say so, in the reader's language.
        message.stopReason?.let { reason ->
            // A turn on a model on the phone that ran out of time says what helps there.
            val appSettings = LocalSettings.current
            val onDevice = reason == "turn_budget" &&
                appSettings.findModelById(message.modelId)?.isOnDevice(appSettings) == true
            Text(
                text = stringResource(stopReasonLabelRes(reason, onDevice)),
                color = colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            )
            // The last reply stopped early (cut off, stopped, out of steps): pick up where it
            // left off, or try the whole answer again.
            // Continue only where it can help (not after the token cap or a safety filter);
            // Retry always.
            if (onContinue != null && !loading && message.role == MessageRole.ASSISTANT) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (me.rerere.rikkahub.service.continueModeFor(reason, message) != null) {
                        me.rerere.rikkahub.ui.components.ui.AppQuietButton(onClick = onContinue, accent = true) {
                            Text(stringResource(R.string.chat_continue), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    me.rerere.rikkahub.ui.components.ui.AppQuietButton(onClick = onRegenerate) {
                        Text(stringResource(R.string.chat_retry), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        // M7g - the reply promised a reminder but set none: one tap asks for it.
        if (onScheduleIt != null && !loading && remember(message.parts) { me.rerere.rikkahub.data.ai.promisesReminderWithoutOne(message) }) {
            me.rerere.rikkahub.ui.components.ui.AppQuietButton(onClick = onScheduleIt, accent = true) {
                Text(stringResource(R.string.chat_schedule_it), style = MaterialTheme.typography.labelLarge)
            }
        }

        // Research upgrade R3.1 - a message sent as Research or Deep says so (regenerating it
        // runs the same depth again).
        message.researchDepth?.let { depth ->
            Text(
                text = stringResource(
                    if (depth == "deep") R.string.research_depth_deep_label else R.string.search_picker_research_title,
                ),
                color = colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(end = 4.dp, top = 2.dp)
            )
        }

        // The action row is on-demand: it stays on the last message and on
        // branch nodes (the switcher lives there); older settled messages show a single
        // overflow button that opens the full actions sheet instead of a permanent row.
        val branchesExist = node.messages.size > 1
        val showActions = actionRowVisible(
            lastMessage = lastMessage,
            loading = loading,
            empty = message.parts.isEmptyUIMessage(),
            branchesExist = branchesExist,
            revealed = actionsRevealed,
            revealComplete = revealComplete,
        )

        // The finished reply settles in one calm beat: once its last word is on screen the
        // buttons open (180 ms), then the stats follow.
        ReplyActionRow(
            visible = showActions,
        ) {
            Column(
                // A reply's first icon sits on the text's left edge (its 48dp touch box hangs out).
                modifier = Modifier
                    .animateContentSize()
                    .then(if (message.role == MessageRole.USER) Modifier else Modifier.offset(x = (-16).dp))
            ) {
                run {
                    ChatMessageActionButtons(
                        message = actionMessage,
                        onRegenerate = onRegenerate,
                        onRegenerateWithModel = onRegenerateWithModel,
                        node = node,
                        onUpdate = onUpdate,
                        onOpenActionSheet = {
                            showActionsSheet = true
                        },
                        onTranslate = onTranslate,
                        onClearTranslation = onClearTranslation,
                        branchEnabled = !generationActive,
                        stats = {
                            // Tapping it opens the details, which also link to the trace sheet
                            // (the same sheet the actions menu opens). It joins the row a beat
                            // after the buttons.
                            ChatMessageNerdLine(
                                message = message,
                                modifier = Modifier.animateEnterExit(enter = ReplyStatsEnter, exit = ReplyStatsExit),
                                onTraceClick = { showTraceSheet = true },
                                model = model,
                            )
                        },
                    )
                }
            }
        }

        // M7a - what the memory extraction after this reply noted, with Undo and Edit. It comes
        // seconds after the reply, so it opens under the buttons instead of pushing them down.
        if (message.role == MessageRole.ASSISTANT) {
            val receiptId = message.id.toString()
            val noted by remember(receiptId) { me.rerere.rikkahub.data.ai.memory.MemoryReceipts.observe(receiptId) }
                .collectAsStateWithLifecycle(initialValue = me.rerere.rikkahub.data.ai.memory.MemoryReceipts.current(receiptId))
            NotedReceiptReveal(visible = !noted.isNullOrEmpty() && revealComplete) {
                NotedReceipt(messageId = receiptId, modifier = Modifier.padding(top = 2.dp))
            }
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
        )

        // Documents Axon made in this reply, with Open, Share and Save.
        MadeFilesList(parts = message.parts)

    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = actionMessage,
            onEdit = onEdit,
            onAskPanel = onAskPanel,
            onDelete = onDelete,
            onShare = onShare,
            onFork = onFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    // The template read and the page write are file IO: off the main thread, then navigate.
                    previewScope.launch {
                        val contentId = try {
                            withContext(Dispatchers.IO) {
                                val htmlContent = buildMarkdownPreviewHtml(
                                    context = context,
                                    markdown = textContent,
                                    colorScheme = colorScheme
                                )
                                WebViewContentCache.store(context.cacheDir, htmlContent)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.w("ChatMessage", "webview preview page not written", e)
                            return@launch
                        }
                        navController.navigate(
                            Screen.WebView(
                                contentId = contentId,
                                storageHost = webViewOriginHost(contentId),
                            )
                        )
                    }
                }
            },
            onRemember = onRememberMessage?.let { callback -> { callback(actionMessage) } },
            onWhyDoYouKnow = if (recalledMemoryIds.isNotEmpty()) {
                { showRecallSheet = true }
            } else null,
            onShowTrace = if (actionMessage.role == MessageRole.ASSISTANT) {
                { showTraceSheet = true }
            } else null,
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }

    if (showRecallSheet) {
        MemoryRecallSheet(
            ids = recalledMemoryIds,
            signalCodes = recalledSignalCodes,
            onDismiss = { showRecallSheet = false },
        )
    }

    if (showTraceSheet) {
        MessageTraceSheet(
            message = actionMessage,
            settings = LocalSettings.current,
            onDismissRequest = { showTraceSheet = false },
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    generationActive: Boolean = loading,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    onOpenMemories: (() -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    /** The message these parts belong to (read-along finds the reply being read by it). */
    messageId: String? = null,
    /** Each text part's "last word is on screen", by block index (see [replyRevealComplete]). */
    revealParts: MutableMap<Int, Boolean>? = null,
    /** The text arrived whole and types in (a room's held reply at its turn). */
    typingIn: Boolean = false,
    /** The message is arriving now: its image stacks fan in once (see [imageStackFresh]). */
    imagesFresh: Boolean = false,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // Phase 10 - tapped plan step (toggles). The plan card AND the tool steps render in
    // THIS block, so the highlight state lives here - no cross-function plumbing.
    var selectedPlanStep by remember { mutableStateOf<Int?>(null) }

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)
    val loadingState by rememberUpdatedState(loading)
    // Built once per parts change: every citation chip and tap reads this map instead of
    // re-parsing every tool output per marker (opening a long brief used to freeze).
    val citationSources = remember(citationToolKey(parts)) { citationSourcesOf(parts) }
    // Rooms: the speaking agent's own name, for hiding a leaked "[Name]:" label.
    val roomRosterForText = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current
    val roomSpeakerName = if (roomRosterForText != null && role == MessageRole.ASSISTANT) {
        assistant?.name?.takeIf { it.isNotBlank() }
    } else {
        null
    }
    // Rooms (C2): a second turn still being written may open with "CHANGED: …"; it never shows.
    val roomMayChange = roomSpeakerName != null && me.rerere.rikkahub.room.RoomMindChange.mayCarry(annotations)
    val citationSourcesState by rememberUpdatedState(citationSources)

    // Research upgrade R3.4 - a tapped citation opens its evidence (quote, date, page) first.
    var citationSheet by remember { mutableStateOf<CitationSource?>(null) }
    citationSheet?.let { source -> CitationSheet(source = source, onDismissRequest = { citationSheet = null }) }
    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            // The resolver now covers search_web items AND deep_research
            // sources; a miss is surfaced, never a silent no-op.
            val source = citationSourcesState[citationId]
            if (source != null) {
                citationSheet = source
                return@handler
            }
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.chat_citation_unavailable),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }
    LaunchedEffect(settings.displaySetting) {
        // Throttle the generation haptic: a 50ms debounce alone stayed silent
        // on fast streams and burst-tapped on slow ones. One pulse per ~400ms while
        // generating is the honest "still working" signal.
        var lastPulseMs = 0L
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (
                    parts.isNotEmpty() && loadingState &&
                    settings.displaySetting.enableMessageGenerationHapticEffect &&
                    now - lastPulseMs >= 400L
                ) {
                    lastPulseMs = now
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought)
    // Key on the full parts content: ANY part changing (a tool flipping Auto -> Pending,
    // a finished tool folding back its output, citations arriving via the Result swap)
    // must re-run the grouping. The previous size + tail-hash key missed every non-tail
    // update — a finished tool could render stuck "running" because only the last part
    // invalidated the remember. O(N) hashing per recomposition is fine (N is small).
    val partsKey = partsContentKey(parts)
    // One answer per turn: an assistant message folds its steps and the sentences written
    // between them into one block; the text after the last step is the answer.
    // While the turn runs, text already shown as an answer never folds away (it folds once, at the end).
    val groupedParts = remember(partsKey, role, loading) {
        parts.groupMessageParts(foldNarration = role == MessageRole.ASSISTANT, turnRunning = loading)
    }
    // Phase 10 - toolCallId -> client-tool round index for plan-step highlighting.
    val toolRoundByCallId = remember(groupedParts) { toolRoundIndexByCallId(groupedParts) }
    // Text that folds into the steps when the turn ends shrinks away in its slot (FoldAway).
    val drawnBlocks = rememberDrawnBlocks(groupedParts, loading)
    // Images side by side are one block; the owner's images sit above his words.
    val imageBlocks = remember(drawnBlocks, role) { imageLayout(drawnBlocks, role) }
    imageBlocks.blocks.fastForEach { drawn ->
        val block = drawn.block
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    // The steps are "working" while they are still the newest thing in the
                    // message; once answer text streams after them they read as done.
                    val stepsWorking = loading && groupedParts.lastOrNull() === block
                    val stepContent: @Composable ChainOfThoughtScope.(ThinkingStep) -> Unit = { step ->
                        when (step) {
                            is ThinkingStep.ReasoningStep -> {
                                key(step.reasoning.createdAt) {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                        interrupted = !generationActive && step.reasoning.finishedAt == null,
                                    )
                                }
                            }

                            is ThinkingStep.ToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageToolStep(
                                onClickCitation = handleClickCitation,
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        generationActive = generationActive,
                                        onToolApproval = onToolApproval,
                                        onToolAnswer = onToolAnswer,
                                        onRerunTool = onRerunTool,
                                        highlighted = selectedPlanStep != null &&
                                            toolRoundByCallId[step.tool.toolCallId] == selectedPlanStep,
                                    )
                                }
                            }

                            is ThinkingStep.ServerToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageServerToolStep(tool = step.tool)
                                }
                            }

                            is ThinkingStep.NarrationStep -> {
                                ChatMessageNarrationStep(text = step.text.text)
                            }
                        }
                    }
                    // The reasoning-only card fades into the steps line in one beat when the
                    // first tool call arrives (ThinkingBlockMorph sizes the slot).
                    ThinkingBlockMorph(block.steps) { steps, card ->
                        if (card) {
                            // A thinking-only block keeps its live reasoning preview in a card.
                            ChainOfThought(
                                steps = steps,
                                collapsedAdaptiveWidth = true,
                                cardColors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.appSurfaces.card.copy(alpha = settings.displaySetting.bubbleOpacity),
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                ),
                                content = stepContent,
                            )
                        } else {
                            // Anything with tool steps folds behind one summary line that opens
                            // them in a sheet; a pending approval holds them open here instead.
                            ChatMessageStepsBlock(
                                steps = steps,
                                working = stepsWorking,
                                loading = loading,
                                generationActive = generationActive,
                                onRerunTool = onRerunTool,
                                onClickCitation = handleClickCitation,
                                inlineStep = stepContent,
                            )
                        }
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> key(block.index) { FoldAway(drawn.shown, if (role == MessageRole.USER) Alignment.End else Alignment.Start) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        // A Text part may carry a `rikkahub.webview` metadata block
                        // emitted by a JS skill. When present we render a tap-to-open
                        // card that routes into BrowserActivity instead of the standard
                        // markdown ("browser as the viewer"). The card returns true on
                        // render so we skip the markdown branch. Only consider for
                        // non-user messages: user messages don't carry this metadata.
                        val renderedAsWebviewCard =
                            role != MessageRole.USER && SkillWebviewCardOrNull(part)
                        // 2026-10-03 perf round - regex replacement was re-folded on every
                        // recomposition (i.e. every streamed token) for every text part;
                        // memoize per text + configured regexes.
                        val displayText = remember(part.text, assistant?.regexes, role, citationSources, roomSpeakerName, roomRosterForText, roomMayChange) {
                            messageDisplayText(part.text, role, assistant, citationSources, roomSpeakerName, roomRosterForText, roomMayChange)
                        }
                        // Replies grow at a steady pace and fresh words fade in; a room's held
                        // reply types in from nothing when it is shown.
                        val paced = if (role == MessageRole.ASSISTANT) {
                            rememberPacedText(
                                displayText,
                                streaming = loading,
                                typeInMs = if (typingIn) me.rerere.rikkahub.room.RoomVisibility.typeInMs(displayText.length) else 0L,
                            )
                        } else {
                            null
                        }
                        val assistantText = paced?.text ?: displayText
                        // Still writing on screen: streaming, or the pacer still flushing the last
                        // words after the stream ended. The size animation and the selectable
                        // shape wait for the last word, and the message hears when it lands.
                        val revealDone = paced?.revealComplete ?: true
                        val revealing = loading || !revealDone
                        // A long reply not parsed yet is drawn empty first. Its arrival is not
                        // animated (it opened under his finger as he scrolled up); the size
                        // animation starts from the first measure that shows it.
                        var sizedOnce by remember { mutableStateOf(me.rerere.rikkahub.ui.components.richtext.markdownShowsAtOnce(assistantText)) }
                        val animateSize = !revealing && sizedOnce
                        val sizeWatch = if (sizedOnce) {
                            Modifier
                        } else {
                            Modifier.onSizeChanged { if (it.height > 0) sizedOnce = true }
                        }
                        if (revealParts != null) {
                            androidx.compose.runtime.DisposableEffect(revealParts, block.index, revealDone) {
                                revealParts[block.index] = revealDone
                                onDispose { revealParts.remove(block.index) }
                            }
                        }
                        // Read-along: the piece being read aloud from this reply is highlighted.
                        val readAloud = me.rerere.rikkahub.ui.context.LocalTTSState.current
                        val speakingKey by readAloud.speakingKey.collectAsStateWithLifecycle()
                        val speakingNow by readAloud.speakingText.collectAsStateWithLifecycle()
                        val spokenText = speakingNow.takeIf { role == MessageRole.ASSISTANT && messageId != null && speakingKey == messageId }
                        val textContent = @Composable {
                            if (role == MessageRole.USER) {
                                val bubbleMaxWidth = with(androidx.compose.ui.platform.LocalDensity.current) {
                                    (androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() * 0.85f)
                                }
                                UserMessageBubble(
                                    opacity = settings.displaySetting.bubbleOpacity,
                                    onClick = onUserMessageClick,
                                    modifier = Modifier.widthIn(max = bubbleMaxWidth),
                                ) {
                                    CollapsibleLongText {
                                        // U8f - what the owner typed reads as typed; only fenced code is styled.
                                        UserMessageText(content = displayText)
                                    }
                                }
                            } else {
                                if (settings.displaySetting.showAssistantBubble) {
                                    Surface(
                                        // See the MarkdownBlock modifier
                                        // below: animate on settle, not while streaming.
                                        modifier = if (animateSize) Modifier.animateContentSize() else Modifier,
                                        shape = AssistantBubbleShape,
                                        // One tier above the page: a reply bubble reads as a soft
                                        // panel, not a grey slab (black mode: barely off-black).
                                        color = MaterialTheme.appSurfaces.card.copy(alpha = settings.displaySetting.bubbleOpacity),
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                    ) {
                                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                            CompositionLocalProvider(LocalStreamTail provides paced?.tail, me.rerere.rikkahub.ui.components.richtext.LocalStreamFx provides paced?.fx, me.rerere.rikkahub.ui.components.richtext.LocalSpokenText provides spokenText) {
                                                MarkdownBlock(
                                                    content = assistantText,
                                                    onClickCitation = handleClickCitation,
                                                    modifier = sizeWatch,
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    CompositionLocalProvider(LocalStreamTail provides paced?.tail, me.rerere.rikkahub.ui.components.richtext.LocalStreamFx provides paced?.fx, me.rerere.rikkahub.ui.components.richtext.LocalSpokenText provides spokenText) {
                                        MarkdownBlock(
                                            content = assistantText,
                                            onClickCitation = handleClickCitation,
                                            // Animation is for the moment
                                            // content SETTLES, not for streaming: retargeting a size
                                            // animation on every chunk fights the scroll position and
                                            // costs a layout animation per token. Not until the
                                            // last word is on screen (the flush clipped it).
                                            modifier = sizeWatch.then(if (animateSize) Modifier.animateContentSize() else Modifier)
                                        )
                                    }
                                }
                            }
                        }

                        // 流式生成期间不启用 SelectionContainer：Markdown 在不断重渲染，
                        // 内部可选择的 Text 会频繁注册/注销，与 Compose 选择工具栏在绘制阶段
                        // 对 selectable 列表的排序产生并发修改，导致 ConcurrentModificationException。
                        // 生成结束后内容稳定，再启用文本选择。
                        // One body for both shapes: when the reply finishes, the rendered text
                        // moves into the selection container instead of being built again (the
                        // rebuild re-parsed long replies from nothing and flashed blank).
                        val body = remember { movableContentOf { content: @Composable () -> Unit -> content() } }
                        if (!renderedAsWebviewCard) {
                            // The text still changes until the last word is revealed: it stays in
                            // the streaming shape until then (selection mid-flush is the crash above).
                            if (revealing) {
                                androidx.compose.runtime.CompositionLocalProvider(
                                    me.rerere.rikkahub.ui.components.richtext.LocalReplyStreaming provides true,
                                ) { body(textContent) }
                            } else {
                                QuotableSelection(
                                    onReadFrom = if (role == MessageRole.ASSISTANT && messageId != null) {
                                        { selected ->
                                            readAloud.speakMessage(
                                                me.rerere.rikkahub.ui.context.readFromHere(displayText, selected),
                                                messageId,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                ) {
                                    SelectionContainer {
                                        body(textContent)
                                    }
                                }
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        // U8d - its first frame, name and length on the same card as a document.
                        VideoAttachment(url = part.url)
                    }

                    is UIMessagePart.Audio -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                        // Inline player first; the open-with chip stays as
                        // the fallback for sources MediaPlayer cannot prepare.
                        InlineAudioPlayer(url = part.url)
                        Surface(
                            onClick = { openAttachment(context, part.url) },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                        }
                    }

                    // A run of images is one card or one fanned stack, drawn at its first image.
                    is UIMessagePart.Image -> imageBlocks.runs[block.index]?.let { run ->
                        ImageStack(images = run, role = role, animateIn = imagesFresh)
                    }

                    is UIMessagePart.Document -> {
                        // U8d - one card: the kind's icon, the name, "PDF · 1.2 MB".
                        DocumentAttachment(url = part.url, fileName = part.fileName, mime = part.mime)
                    }

                    is UIMessagePart.SubAgentResult -> {
                        // Typed background sub-agent completion:
                        // rendered as a system card, never as something the user typed. A team's
                        // join message carries one part per member: the first part draws them all
                        // as one finished team card, and the others are in it.
                        val firstResult = remember(parts) { parts.indexOfFirst { it is UIMessagePart.SubAgentResult } }
                        if (block.index == firstResult) {
                            val results = remember(parts) { parts.filterIsInstance<UIMessagePart.SubAgentResult>() }
                            me.rerere.rikkahub.ui.components.subagent.SubAgentResultCard(
                                results = results,
                                headline = if (results.size == 1) {
                                    stringResource(
                                        R.string.subagent_result_chip_title,
                                        part.label.ifBlank { stringResource(R.string.subagent_team_member_fallback) },
                                    )
                                } else {
                                    null
                                },
                                onClickCitation = handleClickCitation,
                            )
                        }
                    }

                    // A chart the model drew sits in the reply like an image; a team at work gets
                    // its own live card (the dispatch waiting for his OK stays in the steps).
                    is UIMessagePart.Tool -> if (part.isChartCard()) {
                        ChatChartCard(tool = part)
                    } else if (part.isSubAgentTeamCard()) {
                        me.rerere.rikkahub.ui.components.subagent.SubAgentTeamCard(
                            tool = part,
                            assistant = assistant,
                            generationActive = generationActive,
                            onClickCitation = handleClickCitation,
                        )
                    }

                    else -> {
                    }
                }
            } }
        }
    }

    // Annotations (always rendered at the end). SOTA round - memory recall annotations get
    // their own chip (and a live view/edit/forget sheet) instead of joining the citation list.
    val citationAnnotations = remember(annotations) {
        annotations.filterIsInstance<UIMessageAnnotation.UrlCitation>()
    }
    val recalledMemories = remember(annotations) {
        annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
    }
    // SOTA round C - plan->act->reflect: the execution plan drafted before this turn.
    // Collapsible and collapsed by default so it never dominates the answer.
    val plan = remember(annotations) {
        annotations.filterIsInstance<UIMessageAnnotation.Plan>().firstOrNull()
    }
    val planSteps = plan?.steps
    if (!planSteps.isNullOrEmpty()) {
        var planExpanded by remember { mutableStateOf(false) }
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { planExpanded = !planExpanded },
                ) {
                    Icon(
                        imageVector = HugeIcons.ListTodo,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // How far the model says it has got, once it has reported any progress.
                    val planDone = plan.statuses.count { it == "done" }
                    val planProgress = if (plan.statuses.any { it != "pending" }) " · $planDone/${planSteps.size}" else ""
                    Text(
                        text = pluralStringResource(R.plurals.chat_message_plan_header, planSteps.size, planSteps.size) + planProgress,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier
                            .size(16.dp)
                            .rotate(if (planExpanded) 180f else 0f),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (planExpanded) {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        planSteps.fastForEachIndexed { index, step ->
                            // SOTA plan 6.3 - live status marks: done / running / failed /
                            // pending. Old rows (no statuses) render without a mark change.
                            val status = plan?.statuses?.getOrNull(index).orEmpty()
                            val glyph = when (status) {
                                "done" -> "\u2713"
                                "running" -> "\u25CF"
                                "failed" -> "\u2715"
                                else -> "\u25CB"
                            }
                            val glyphColor = when (status) {
                                "running" -> MaterialTheme.colorScheme.primary
                                "failed" -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            val stepSelected = selectedPlanStep == index
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        selectedPlanStep = if (stepSelected) null else index
                                    }
                                    .background(
                                        if (stepSelected) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                        } else {
                                            Color.Transparent
                                        },
                                    )
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = glyph,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = glyphColor,
                                )
                                Text(
                                    text = "${index + 1}. $step",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (status == "pending") {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    // SOTA round C - reflection outcome on a force-ended turn (collapsible; a give-up
    // starts expanded so the reason is immediately visible).
    val reflection = remember(annotations) {
        annotations.filterIsInstance<UIMessageAnnotation.Reflection>().firstOrNull()
    }
    if (reflection != null) {
        var reflectionExpanded by remember { mutableStateOf(reflection.gaveUp) }
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { reflectionExpanded = !reflectionExpanded },
                ) {
                    Icon(
                        imageVector = HugeIcons.AiBrain01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(
                            if (reflection.gaveUp) R.string.chat_message_reflection_gave_up
                            else R.string.chat_message_reflection_retry
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = HugeIcons.ArrowDown01,
                        contentDescription = null,
                        modifier = Modifier
                            .size(16.dp)
                            .rotate(if (reflectionExpanded) 180f else 0f),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (reflectionExpanded && reflection.note.isNotBlank()) {
                    Text(
                        text = reflection.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
    val toolSources = rememberToolCitationSources(parts)
    if (toolSources.isNotEmpty() || citationAnnotations.isNotEmpty() || recalledMemories.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand && citationAnnotations.isNotEmpty()) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        citationAnnotations.fastForEachIndexed { index, annotation ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                Text(
                                    text = buildAnnotatedString {
                                        append("${index + 1}. ")
                                        withLink(LinkAnnotation.Url(annotation.url)) {
                                            append(annotation.title.urlDecode())
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
            // What the reply drew on, as one row of small chips.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                if (toolSources.isNotEmpty()) {
                    ToolCitationSourcesDisclosure(
                        sources = toolSources,
                        onOpenSource = handleClickCitation,
                    )
                }
                if (recalledMemories.isNotEmpty()) {
                    MessageMetaChip(
                        icon = HugeIcons.AiBrain01,
                        text = recalledMemories.sumOf { it.count }.let { count ->
                            pluralStringResource(R.plurals.memory_recall_used, count, count)
                        },
                        onClick = { onOpenMemories?.invoke() },
                    )
                }
                if (citationAnnotations.isNotEmpty()) {
                    MessageMetaChip(
                        icon = HugeIcons.Link01,
                        text = stringResource(R.string.citations_count, citationAnnotations.size),
                        onClick = { expand = !expand },
                    )
                }
            }
        }
    }
}


/**
 * Full-protocol follow-up (L2-F3): label for the loop stop marker on a capped turn. [onDevice]:
 * the reply ran on a model on the phone, whose time limit has its own advice.
 */
internal fun stopReasonLabelRes(reason: String, onDevice: Boolean = false): Int = when (reason) {
    "turn_budget" -> if (onDevice) R.string.chat_stop_reason_turn_budget_local else R.string.chat_stop_reason_turn_budget
    "token_budget" -> R.string.chat_stop_reason_token_budget
    "loop_guard" -> R.string.chat_stop_reason_loop_guard
    "max_steps" -> R.string.chat_stop_reason_max_steps
    "tool_errors" -> R.string.chat_stop_reason_tool_errors
    // A reply cut off by the token limit used to render as a finished
    // answer; it now says so, and its unfinished tool calls are not executed.
    "truncated" -> R.string.chat_stop_reason_truncated
    "context_full" -> R.string.chat_stop_reason_context_full
    // STOP_REASON_CANCELLED was stamped on user-stopped turns but had no
    // label, so it fell into the generic "stopped early before finishing" below.
    "cancelled" -> R.string.chat_stop_reason_cancelled
    "failed" -> R.string.chat_stop_reason_failed
    "interrupted" -> R.string.chat_stop_reason_interrupted
    "filtered" -> R.string.chat_stop_reason_filtered
    else -> R.string.chat_stop_reason_generic
}

/** The user's message: the warm bubble colour (the bubble-opacity setting is kept), 20/20/6/20 corners. */
@Composable
internal fun UserMessageBubble(
    opacity: Float,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // A bubble with nothing to do on tap is not a button: no ripple, not announced as one.
    if (onClick != null) {
        Surface(
            modifier = modifier.animateContentSize(),
            shape = UserBubbleShape,
            color = MaterialTheme.appSurfaces.userBubble.copy(alpha = opacity),
            contentColor = MaterialTheme.colorScheme.onSurface,
            onClick = onClick,
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), content = content)
        }
    } else {
        Surface(
            modifier = modifier.animateContentSize(),
            shape = UserBubbleShape,
            color = MaterialTheme.appSurfaces.userBubble.copy(alpha = opacity),
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), content = content)
        }
    }
}

/**
 * The last message shows its buttons once settled: its stream ended and its last word is on screen
 * ([revealComplete]), not when the network ends mid-reveal. An older one when tapped, or always
 * with versions.
 */
internal fun actionRowVisible(
    lastMessage: Boolean,
    loading: Boolean,
    empty: Boolean,
    branchesExist: Boolean,
    revealed: Boolean,
    revealComplete: Boolean = true,
): Boolean = if (lastMessage) !loading && revealComplete else !empty && (branchesExist || revealed)

/** The height a long prompt shows: all of it, or ten lines' worth when it runs past twelve and is folded. */
internal fun collapsedHeightPx(fullPx: Int, thresholdPx: Int, collapsedPx: Int, expanded: Boolean): Int =
    if (expanded || fullPx <= thresholdPx) fullPx else collapsedPx

/**
 * A long pasted prompt folds to about ten lines with a fade and "Show more"; anything up to
 * twelve lines shows whole.
 */
@Composable
internal fun CollapsibleLongText(content: @Composable () -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val lineHeight = LocalTextStyle.current.lineHeight.takeIf { it.isSp }?.let { with(density) { it.toDp() } } ?: 24.dp
    var expanded by rememberSaveable { mutableStateOf(false) }
    var overflows by remember { mutableStateOf(false) }
    val fadeColor = MaterialTheme.appSurfaces.userBubble
    Column(modifier = Modifier.animateContentSize(tween(200))) {
        Box {
            androidx.compose.ui.layout.Layout(
                content = content,
                modifier = Modifier.clipToBounds(),
            ) { measurables, constraints ->
                val placeable = measurables.first().measure(constraints.copy(maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
                val threshold = (lineHeight * 12).roundToPx()
                val height = collapsedHeightPx(placeable.height, threshold, (lineHeight * 10).roundToPx(), expanded)
                val over = placeable.height > threshold
                if (over != overflows) overflows = over
                layout(placeable.width, height) { placeable.place(0, 0) }
            }
            if (overflows && !expanded) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .drawBehind {
                            val fade = minOf(24.dp.toPx(), size.height)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    1f to fadeColor,
                                    startY = size.height - fade,
                                    endY = size.height,
                                ),
                                topLeft = Offset(0f, size.height - fade),
                                size = Size(size.width, fade),
                            )
                        },
                )
            }
        }
        if (overflows) {
            Text(
                text = stringResource(if (expanded) R.string.chat_message_show_less else R.string.chat_message_show_more),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.appSurfaces.onAccentContainer,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.small)
                    .clickable { expanded = !expanded }
                    .padding(vertical = 6.dp),
            )
        }
    }
}

/**
 * A text part as it is drawn, before the reveal paces it: what [MarkdownBlock] is given. The chat
 * parses long finished replies ahead with this same text (warmReplyParses), so it must stay the
 * one place that decides it.
 */
internal fun messageDisplayText(
    text: String,
    role: MessageRole,
    assistant: Assistant?,
    citationSources: Map<String, CitationSource>,
    roomSpeakerName: String? = null,
    roomRoster: me.rerere.rikkahub.ui.components.room.RoomRoster? = null,
    roomMayChange: Boolean = false,
): String {
    val source = if (roomMayChange) me.rerere.rikkahub.room.RoomMindChange.withoutMarker(text, roomSpeakerName.orEmpty()) else text
    // Replies saved before the DSML filter: never show DeepSeek's raw tool markup.
    return (if (role == MessageRole.ASSISTANT) me.rerere.ai.provider.providers.openai.stripDsmlMarkup(source) else source).replaceRegexes(
        assistant = assistant,
        scope = if (role == MessageRole.USER) {
            AssistantAffectScope.USER
        } else {
            AssistantAffectScope.ASSISTANT
        },
        visual = true,
    ).let { replaced ->
        // Verify model-authored citation
        // chips against the tool results: real host wins, fabricated
        // ids read as unverified instead of looking clickable.
        if (role == MessageRole.ASSISTANT) {
            normalizeCitationMarkers(replaced, citationSources)
        } else {
            replaced
        }
    }.let { shown ->
        // Rooms: an agent's own leaked "[Name]:" label is not shown, and
        // @mentions take each agent's colour.
        if (roomSpeakerName != null && role == MessageRole.ASSISTANT && roomRoster != null) {
            me.rerere.rikkahub.room.RoomText.linkifyMentions(
                text = me.rerere.rikkahub.room.RoomText.stripSpeakerPrefix(shown, roomSpeakerName),
                members = roomRoster.members.map { it.id },
                names = roomRoster.members.associate { it.id to it.name },
                inkArgb = { id -> roomRoster.peer(id)?.ink?.ink?.toArgb() },
            )
        } else {
            shown
        }
    }
}

private val QuoteMenuKey = Any()
private val ExplainMenuKey = Any()
private val ReadFromMenuKey = Any()

/**
 * Adds Quote and Explain to the menu of a text selection in a message. Both take the selected
 * text through the menu's own Copy, caught before it reaches the system clipboard (see
 * [me.rerere.rikkahub.ui.context.SelectionCapture]); outside the chat page there is no
 * [LocalQuoteSink] and the menu is left as it is.
 */
@Composable
private fun QuotableSelection(
    /** Reads the reply aloud from the selection on; null leaves the item out. */
    onReadFrom: ((String) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val sink = me.rerere.rikkahub.ui.context.LocalQuoteSink.current
    if (sink == null) {
        content()
        return
    }
    val scope = rememberCoroutineScope()
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    // The selection's Copy writes to the clipboard it finds in composition: this one, which hands
    // the text to the action instead of the system clipboard while an action waits for it.
    val systemClipboard = androidx.compose.ui.platform.LocalClipboard.current
    val capture = remember(systemClipboard) { me.rerere.rikkahub.ui.context.SelectionCapture(systemClipboard) }
    // The menu's Copy action, captured each time the menu is built.
    val copyAction = remember { arrayOfNulls<(androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession) -> Unit>(1) }
    val quoteLabel = stringResource(R.string.chat_quote_action)
    val explainLabel = stringResource(R.string.chat_explain_action)
    val readFromLabel = stringResource(R.string.chat_read_from_here)
    val unreadable = stringResource(R.string.chat_selection_unreadable)
    fun takeSelection(
        session: androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession,
        use: (String) -> Unit,
    ) {
        val copy = copyAction[0]
        if (copy == null) {
            session.close()
            toaster.show(unreadable)
            return
        }
        scope.launch {
            val text = capture.capture { copy(session) }
            // Never a silent no-op: a selection that could not be read says so.
            if (text.isNullOrBlank()) toaster.show(unreadable) else use(text)
        }
    }
    Box(
        modifier = Modifier
            .filterTextContextMenuComponents { component ->
                if (component is androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem &&
                    component.key == androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys.CopyKey
                ) {
                    copyAction[0] = component.onClick
                }
                true
            }
            .appendTextContextMenuComponents {
                item(key = QuoteMenuKey, label = quoteLabel) { takeSelection(this, sink.onQuote) }
                item(key = ExplainMenuKey, label = explainLabel) { takeSelection(this, sink.onExplain) }
                if (onReadFrom != null) {
                    item(key = ReadFromMenuKey, label = readFromLabel) { takeSelection(this, onReadFrom) }
                }
            },
    ) {
        CompositionLocalProvider(androidx.compose.ui.platform.LocalClipboard provides capture) {
            content()
        }
    }
}

/** E1 - one mid-task note under the reply that read it: quiet, right-aligned like the owner's own text. */
@Composable
private fun SteerNote(text: String) {
    androidx.compose.foundation.layout.Column(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Text(
            text = stringResource(R.string.chat_steer_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .padding(top = 2.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

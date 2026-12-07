package me.rerere.rikkahub.ui.pages.chat
import kotlinx.coroutines.flow.first

import me.rerere.rikkahub.ui.components.ui.NamedGreeting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Loading03
import me.rerere.hugeicons.stroke.Task01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowDown02
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import me.rerere.ai.core.MessageRole
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.heightIn
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.ui.modifier.softShadow
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.ListSelectableItem
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import me.rerere.rikkahub.ui.components.room.showsLiveTray

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"
private const val StreamHealthKey = "StreamHealth"

/** Rooms: the links a reply's search and research results carry (what its "Sources" chip lists). */
private fun roomToolLinks(message: UIMessage): List<String> =
    me.rerere.rikkahub.ui.components.message.collectToolCitationSources(message.parts).map { it.url }

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    /** Whether the list follows a streaming reply; the page pauses it when it jumps. */
    follow: FollowState = remember { FollowState() },
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onRegenerateWithModel: ((UIMessage, Uuid?) -> Unit)? = null,
    onEdit: (UIMessage) -> Unit = {},
    onAskPanel: (UIMessage) -> Unit = {},
    onContinue: () -> Unit = {},
    onScheduleIt: () -> Unit = {},
    /** False while the chat's saved messages are still being read: no greeting yet. */
    conversationLoaded: Boolean = true,
    /** Shrinks this chat now (the long-chat warning's button); null hides it. */
    onShrinkNow: (() -> Unit)? = null,
    onForkMessage: (UIMessage) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onClickStarterPrompt: (String) -> Unit = {},
    /** True while the composer already holds a draft; hides the starter pills. */
    composerHasText: Boolean = false,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onRememberMessage: ((UIMessage) -> Unit)? = null,
    /** The words in "Search this chat"; the outline list shows only the messages with them. */
    outlineQuery: String = "",
    onRoomContinue: (() -> Unit)? = null,
    onRoomStop: (() -> Unit)? = null,
    /** Rooms: the closing line's Decide chip, with the round's question (arms Decide with it in the composer). */
    onRoomDecide: (String) -> Unit = {},
    /** Rooms: reply to this agent message (swipe right on it). */
    onReplyTo: ((UIMessage) -> Unit)? = null,
    /** Rooms: the claims list; its sources tell "same source" agreement apart. */
    roomClaims: List<me.rerere.rikkahub.data.db.entity.RoomClaimEntity> = emptyList(),
    /** U6 - where the replies that came while away start: a "N new" line above that message. */
    newReplies: UnreadMark? = null,
    /** U7 - live rows for a new chat (waiting, due, running); they take the suggestions' places. */
    startRows: List<StartRow> = emptyList(),
    onOpenStartRow: (StartRow) -> Unit = {},
    /**
     * Once per finished turn, when its finish beat has landed: the reply's last word is on screen,
     * its buttons have opened and its stats followed. The place for the "done" haptic.
     */
    onReplySettled: () -> Unit = {},
    /** Rooms (C4): this visit's seen mark, for the "Since you left" card; null outside rooms. */
    roomCatchUp: me.rerere.rikkahub.room.RoomCatchUpVisit? = null,
    /** The card was tapped or scrolled away. */
    onRoomCatchUpDone: () -> Unit = {},
    /** Rooms (N3): a chat room shows no closing line, round line or standing card. */
    roomSocial: Boolean = false,
) {
    AnimatedContent(
        targetState = previewMode,
        label = "ChatListMode",
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        }
    ) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                searchQuery = outlineQuery,
                conversation = conversation,
                settings = settings,
                hazeState = hazeState,
                onJumpToMessage = onJumpToMessage,
                animatedVisibilityScope = this@AnimatedContent,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                errors = errors,
                follow = follow,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = onRegenerate,
                onRegenerateWithModel = onRegenerateWithModel,
                onEdit = onEdit,
                onAskPanel = onAskPanel,
                onContinue = onContinue,
                onScheduleIt = onScheduleIt,
                conversationLoaded = conversationLoaded,
                onShrinkNow = onShrinkNow,
                onForkMessage = onForkMessage,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onClickStarterPrompt = onClickStarterPrompt,
                composerHasText = composerHasText,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                animatedVisibilityScope = this@AnimatedContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onRerunTool = onRerunTool,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                onRememberMessage = onRememberMessage,
                onRoomContinue = onRoomContinue,
                onRoomStop = onRoomStop,
                onRoomDecide = onRoomDecide,
                onReplyTo = onReplyTo,
                roomClaims = roomClaims,
                newReplies = newReplies,
                startRows = startRows,
                onOpenStartRow = onOpenStartRow,
                onReplySettled = onReplySettled,
                roomCatchUp = roomCatchUp,
                roomSocial = roomSocial,
                onRoomCatchUpDone = onRoomCatchUpDone,
            )
        }
    }
}

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    follow: FollowState,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    // No default: one used to let ChatList drop it, so "regenerate with model" never reached the chat.
    onRegenerateWithModel: ((UIMessage, Uuid?) -> Unit)?,
    onEdit: (UIMessage) -> Unit,
    onAskPanel: (UIMessage) -> Unit,
    onContinue: () -> Unit,
    onScheduleIt: () -> Unit,
    conversationLoaded: Boolean,
    onShrinkNow: (() -> Unit)?,
    onForkMessage: (UIMessage) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onClickStarterPrompt: (String) -> Unit,
    composerHasText: Boolean = false,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onRememberMessage: ((UIMessage) -> Unit)? = null,
    onRoomContinue: (() -> Unit)? = null,
    onRoomStop: (() -> Unit)? = null,
    /** Rooms: the closing line's Decide chip, with the round's question (arms Decide with it in the composer). */
    onRoomDecide: (String) -> Unit = {},
    onReplyTo: ((UIMessage) -> Unit)? = null,
    roomClaims: List<me.rerere.rikkahub.data.db.entity.RoomClaimEntity> = emptyList(),
    newReplies: UnreadMark? = null,
    startRows: List<StartRow> = emptyList(),
    onOpenStartRow: (StartRow) -> Unit = {},
    onReplySettled: () -> Unit = {},
    roomCatchUp: me.rerere.rikkahub.room.RoomCatchUpVisit? = null,
    onRoomCatchUpDone: () -> Unit = {},
    roomSocial: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    // U8b - reply failures sit in the chat; a new one gives a short reject buzz (not the ones
    // already there when the chat opened).
    val (replyErrors, floatingErrors) = remember(errors) { me.rerere.rikkahub.ui.components.ui.splitReplyErrors(errors) }
    val errorHaptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    val seenReplyErrors = remember(conversation.id) { replyErrors.mapTo(HashSet()) { it.id } }
    LaunchedEffect(replyErrors) {
        if (replyErrors.any { seenReplyErrors.add(it.id) }) errorHaptics.reject()
    }
    val loadingState by rememberUpdatedState(loading)
    var isRecentScroll by remember { mutableStateOf(false) }
    // The question pinned at the top for its answer, and the room kept under the answer for it.
    var pinGroupId by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    var pinSpacerPx by remember(conversation.id) { androidx.compose.runtime.mutableIntStateOf(0) }
    // The room the answer still needs (0 once it is taller than the screen), and the slack added
    // to it while the pin holds; the spacer is their sum.
    var pinRoomPx by remember(conversation.id) { androidx.compose.runtime.mutableIntStateOf(0) }
    var pinSlackPx by remember(conversation.id) { androidx.compose.runtime.mutableIntStateOf(0) }
    var wasLoadingForPin by remember(conversation.id) { mutableStateOf(loading) }
    // The end of a turn: the stream has ended but the reply is still revealing its last words
    // (reported by the last message), then its buttons open. The live line, the follow and the
    // done signal wait for that, not for the network.
    var lastReplyRevealed by remember(conversation.id) { mutableStateOf(true) }
    var replySettling by remember(conversation.id) { mutableStateOf(false) }
    var settleFollows by remember(conversation.id) { mutableStateOf(false) }
    var wasLoadingForFinish by remember(conversation.id) { mutableStateOf(loading) }
    // The live line's readings: sampled here for the whole turn (from its first moment, so the
    // first word is timed), not in the list item, which scrolling away would dispose.
    var streamHealth by remember { mutableStateOf<me.rerere.rikkahub.ui.components.message.StreamHealth?>(null) }
    val latestConversation by rememberUpdatedState(conversation)
    val latestSettings by rememberUpdatedState(settings)
    val trackHealth = loading && settings.displaySetting.showTokenUsage
    LaunchedEffect(trackHealth) {
        // When the stream ends the line keeps its last reading until the reply's last words are
        // shown (it leaves with the finish beat, not with the network).
        if (!trackHealth) return@LaunchedEffect
        streamHealth = null
        me.rerere.rikkahub.ui.components.message.trackStreamHealth(
            reply = { latestConversation.messageNodes.lastOrNull()?.currentMessage },
            otherModel = { message ->
                me.rerere.rikkahub.ui.components.message.otherModelName(
                    message,
                    latestSettings.getCurrentChatModel()?.id,
                ) { id -> latestSettings.findModelById(id)?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) }?.takeIf { it.isNotBlank() } }
            },
            onReading = { streamHealth = it },
            // The running cost is priced with the model writing the reply.
            model = { message ->
                message?.modelId?.let { latestSettings.findModelById(it) } ?: latestSettings.getCurrentChatModel()
            },
        )
    }
    // Follows a streaming reply by what the user does: a drag toward older messages stops it,
    // coming back to the bottom (or the jump pill, or a new reply) resumes it. The pixel test
    // alone broke when a big block (code, table, card) landed at once.
    val followConnection = remember(follow) {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(
                available: androidx.compose.ui.geometry.Offset,
                source: androidx.compose.ui.input.nestedscroll.NestedScrollSource,
            ): androidx.compose.ui.geometry.Offset {
                if (source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) {
                    if (available.y > 0f) follow.onUserDragTowardOlder() else if (available.y < 0f) follow.onUserDragTowardNewer()
                }
                return androidx.compose.ui.geometry.Offset.Zero
            }
        }
    }
    val density = LocalDensity.current
    val activity = LocalActivity.current as? me.rerere.rikkahub.RouteActivity

    // The listener is registered once; it reads the CURRENT settings and insets (it kept the
    // first composition's, so turning volume-key scrolling off did nothing until the chat reopened).
    val currentSettings by androidx.compose.runtime.rememberUpdatedState(settings)
    val currentPadding by androidx.compose.runtime.rememberUpdatedState(innerPadding)
    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (currentSettings.displaySetting.enableVolumeKeyScroll) {
                val bottomPaddingPx = with(density) {
                    (32.dp + currentPadding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - bottomPaddingPx) *
                    currentSettings.displaySetting.volumeKeyScrollRatio
                scope.launch {
                    // Paging back through a streaming reply stops it being dragged to the bottom.
                    if (isVolumeUp) follow.onJump()
                    state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount)
                }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    fun List<LazyListItemInfo>.isAtBottom(): Boolean {
        val lastItem = lastOrNull() ?: return false
        // The current insets (a long-running reader of this kept the first composition's).
        val inputBarHeight = with(density) { currentPadding.calculateBottomPadding().toPx() }
        // A pinned turn's slack under the answer is not content: the list is at its end above it.
        val slack = if (lastItem.key == ScrollBottomKey) pinSlackPx else 0
        val lastPos = lastItem.offset + lastItem.size - slack
        val inputPos = (state.layoutInfo.viewportEndOffset - inputBarHeight.roundToInt())
        // println("lastPos = $lastPos, inputPos = $inputPos  | ${lastPos <= inputPos - 8}")
        return lastPos <= inputPos - 8
    }

    // 聊天选择
    val selectedItems = remember { mutableStateListOf<Uuid>() }
    var selecting by remember { mutableStateOf(false) }
    // Back ends message selection first instead of leaving the chat.
    androidx.activity.compose.BackHandler(enabled = selecting) {
        selecting = false
        selectedItems.clear()
    }
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state)

    // 对话大小警告对话框
    // SOTA round C - the token side of the warning is window-relative, so resolve the
    // conversation's model window before deciding.
    val sizeModel = conversation.chatModelId?.let { id -> settings.findModelById(id) }
        ?: settings.getCurrentChatModel()
    val sizeWindow = sizeModel?.let { settings.resolveContextLength(it) }
    val sizeInfo = rememberConversationSizeInfo(conversation, sizeWindow)
    var showSizeWarningDialog by remember(conversation.id) { mutableStateOf(LongChatWarnings.shouldShow(conversation.id)) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = {
                LongChatWarnings.markShown(conversation.id)
                showSizeWarningDialog = false
            },
            onShrink = onShrinkNow,
        )
    }

    val assistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    // The avatar, name and model on a turn belong to the member that produced it ([speakerAssistantOf]).
    val assistantById = remember(settings.assistants) {
        settings.assistants.associateBy { it.id }
    }
    val assistantFor = remember(assistantById, conversation.assistantId) {
        { message: UIMessage -> speakerAssistantOf(message, assistantById, conversation.assistantId) }
    }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    // 2026-10-03 perf round - keyed by list IDENTITY (===) instead of content equals:
    // every messageNodes mutation site replaces the list (copy / new list), so identity
    // changes exactly when content does - while a plain remember(key) deep-equals the
    // whole node list on every recomposition (i.e. per streamed chunk). If a future path
    // ever mutates the list in place, revert to remember(conversation.messageNodes).
    val roomRoster = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current
    val roomPresence = me.rerere.rikkahub.ui.components.room.LocalRoomPresence.current
    // The previous grouping, so the groups a chunk did not touch keep their instances.
    val lastGroups = remember(conversation.id) { arrayOf<List<AutoCompactionMessageGroup>>(emptyList()) }
    val displayGroups = rememberByReference(conversation.messageNodes) {
        conversation.messageNodes.visibleInChat().groupAutomaticCompactionMessages(lastGroups[0]).also { lastGroups[0] = it }
    }
    val displayGroupsLatest by rememberUpdatedState(displayGroups)
    // A Daily brief's request turn stays hidden; the reply under it opens with a dated divider.
    val briefTurns = rememberByReference(conversation.messageNodes) {
        conversation.messageNodes.dailyBriefTurnsBefore(displayGroups)
    }
    // M7e - rooms: each blind vote's tally, keyed by the round's last answer.
    val decideTallies = rememberByReference(conversation.messageNodes) {
        if (roomRoster == null) emptyMap() else me.rerere.rikkahub.room.RoomDecide.tallies(conversation.currentMessages)
    }
    // Rooms: hand-off connectors and folded side talk. Only the running round's talk is live:
    // what follows its owner message (the round's anchor, else the owner's latest message).
    val sideTalkOpened = remember(conversation.id) { androidx.compose.runtime.mutableStateMapOf<Uuid, Boolean>() }
    val roomRoundRunning = roomRoster != null && (roomPresence.active || loading)
    val roomLiveFrom = if (!roomRoundRunning) {
        Int.MAX_VALUE
    } else {
        roomPresence.anchorId?.let { anchor -> displayGroups.indexOfFirst { it.displayMessage.id == anchor } }?.takeIf { it >= 0 }
            ?: displayGroups.indexOfLast { me.rerere.rikkahub.room.RoomAside.opensRound(it.displayMessage) }
    }
    val roomLiveIds = roomPresence.streamingMessageIds
    // Rooms: where the room stands, under the last reply of the round it describes; only when they
    // really disagree, or once he asked for a sum-up of that round.
    var roomSumUpAsked by remember(conversation.id) { mutableStateOf<String?>(null) }
    val roomStanding = remember(conversation.messageNodes, conversation.roomConfig.standing, roomRoster, roomSumUpAsked, roomSocial) {
        conversation.roomConfig.standing?.takeIf { standing ->
            roomRoster != null && !roomSocial && me.rerere.rikkahub.ui.components.room.roomStandingShows(
                standing,
                summedUp = roomSumUpAsked == standing.anchorId ||
                    me.rerere.rikkahub.room.RoomSumUp.summedUp(conversation.currentMessages, standing.anchorId),
            )
        }
    }
    val roomNames = remember(roomRoster) { roomRoster?.members?.associate { it.id to it.name }.orEmpty() }
    // Rooms: once a round settles, one quiet closing line under it (none while one runs).
    val roomClosing = remember(
        conversation.messageNodes,
        conversation.roomConfig.lastRound,
        conversation.roomConfig.standing,
        roomRoster,
        roomRoundRunning,
        roomSocial,
    ) {
        // A chat room has no closing line (nor its chips and round line): it is a chat, not a meeting.
        if (roomRoster == null || roomRoundRunning || roomSocial) {
            null
        } else {
            me.rerere.rikkahub.room.RoomRoundSummary.of(
                conversation.roomConfig.lastRound,
                conversation.currentMessages,
                roomRoster.hostId,
                standing = conversation.roomConfig.standing,
                names = roomNames,
            )
        }
    }?.takeIf { !roomPresence.continueOffer && !roomPresence.needsYou && conversation.roomConfig.teamTask?.active != true }
    // Rooms (C1): each round's lone dissent (its reply never folds and says "dissents"), and how
    // each "agrees" came about. Read again as messages come and go and when a round ends, not on
    // every streamed chunk (the sources mean parsing search results).
    val roomDissents = remember(conversation.messageNodes.size, roomRoundRunning, conversation.roomConfig.standing, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            me.rerere.rikkahub.room.RoomDissent.marks(conversation.currentMessages, roomRoster.hostId, conversation.roomConfig.standing, roomNames)
        }
    }
    // Rooms (C2): each changed mind, by the reply that carries its line ("Vera changed their mind").
    val roomMindChanges = remember(conversation.messageNodes.size, roomRoundRunning, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            me.rerere.rikkahub.room.RoomMindChange.marks(conversation.currentMessages, roomRoster.hostId)
        }
    }
    // Kept per round: a new message reads only its own round, not the whole transcript.
    val roomAgreementCache = remember(conversation.id) { me.rerere.rikkahub.room.RoomAgreementCache() }
    val roomAgreements = remember(conversation.messageNodes.size, roomRoundRunning, roomClaims, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            roomAgreementCache.agreements(conversation.currentMessages, roomRoster.hostId, roomClaims, ::roomToolLinks)
        }
    }
    // Rooms: the round's line under the closing line: who agrees, on how many makers and sources.
    val roomRoundLine = remember(roomClosing, roomClaims, modelById) {
        val closing = roomClosing ?: return@remember null
        val hostId = roomRoster?.hostId ?: return@remember null
        val messages = conversation.currentMessages
        val sources = me.rerere.rikkahub.room.RoomIndependence.roundSources(messages, closing.anchorId, hostId, roomClaims, ::roomToolLinks)
        val round = messages.dropWhile { it.id != closing.anchorId }.drop(1)
        me.rerere.rikkahub.room.RoomRoundLine.of(
            agreeing = closing.agreeing,
            dissenter = closing.dissenter,
            // Only what a member wrote this round names its maker; a 👍 alone adds none.
            makerOf = me.rerere.rikkahub.room.RoomIndependence.writtenMaker(round, hostId) { modelId ->
                modelById[modelId]?.let { me.rerere.rikkahub.ui.components.room.ModelFamily.of(it.modelId, it.displayName)?.key }
            },
            sourcesOf = { sources[it].orEmpty() },
        )
    }
    // One soft tick when a round settles into that line (not when the chat opens on an old one).
    val settleHaptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    var roomRoundSeen by remember(conversation.id) { mutableStateOf(false) }
    LaunchedEffect(roomRoundRunning) {
        if (roomRoundRunning) roomRoundSeen = true
    }
    LaunchedEffect(roomClosing) {
        if (me.rerere.rikkahub.room.RoomRoundSummary.settleBeat(roomRoundSeen, roomClosing)) {
            settleHaptics.tick()
            roomRoundSeen = false
        }
    }
    // Rooms (C4): "Since you left": what the room did while he was away, from this visit's mark.
    // Read again as messages come and go and when a round ends, not on every streamed chunk.
    val roomCatchUpCard = remember(
        roomCatchUp,
        conversation.messageNodes.size,
        roomRoundRunning,
        conversation.roomConfig.lastRound,
        conversation.roomConfig.standing,
        roomRoster,
    ) {
        val visit = roomCatchUp
        val roster = roomRoster
        if (visit == null || roster == null || conversation.roomConfig.asideOf != null) {
            null
        } else {
            me.rerere.rikkahub.room.RoomCatchUp.card(
                conversation.currentMessages,
                visit,
                roster.hostId,
                roomNames,
                conversation.roomConfig.lastRound,
                conversation.roomConfig.standing,
            )
        }
    }
    // His first scroll gesture puts it away.
    val latestCatchUpDone by rememberUpdatedState(onRoomCatchUpDone)
    LaunchedEffect(state, roomCatchUpCard != null) {
        if (roomCatchUpCard == null) return@LaunchedEffect
        state.interactionSource.interactions.first { it is androidx.compose.foundation.interaction.DragInteraction.Start }
        latestCatchUpDone()
    }
    val roomStandingAt = remember(displayGroups, roomStanding?.anchorId) {
        if (roomStanding == null) {
            -1
        } else {
            me.rerere.rikkahub.ui.components.room.roomStandingIndex(displayGroups.map { it.displayMessage }, roomStanding.anchorId)
        }
    }
    // Rooms: a long reply folds at about eight lines of text (its name sits above the fold).
    val roomFoldHeight = with(LocalDensity.current) {
        val line = MaterialTheme.typography.bodyLarge.lineHeight.takeIf { it.isSp } ?: 24.sp
        (line * settings.displaySetting.fontSizeRatio).toDp() * ROOM_FOLD_LINES
    }
    val threadDecor = remember(displayGroups, roomRoster, roomLiveFrom, roomLiveIds, sideTalkOpened.toMap(), roomDissents) {
        if (roomRoster == null) {
            emptyList()
        } else {
            me.rerere.rikkahub.ui.components.room.RoomThread.decorate(
                messages = displayGroups.map { it.displayMessage },
                liveFrom = roomLiveFrom,
                liveIds = roomLiveIds,
                opened = sideTalkOpened.filterValues { it }.keys,
                keep = roomDissents.keys,
            )
        }
    }
    val lastMessageNodeId = displayGroups.lastOrNull()?.terminalNode?.id
    // Each reply is told the model of the reply before it (a switch is named once). Not in
    // rooms, where every member already carries its own header.
    val replyModelsBefore = remember(displayGroups, roomRoster) {
        if (roomRoster != null) {
            emptyList()
        } else {
            previousReplyModels(displayGroups.map { it.displayMessage.role to it.displayMessage.modelId })
        }
    }

    // Once the assistant's text is visibly streaming the loader
    // row yields to the in-text caret; before that it is the only sign of life.
    // Rooms show who is working in the tray instead of the loader.
    val lastStreamsText = roomRoster != null || conversation.messageNodes.lastOrNull()?.currentMessage
        ?.let {
            it.role == me.rerere.ai.core.MessageRole.ASSISTANT && it.toText().isNotBlank()
        } == true

    // The signature orb: it breathes above the empty chat's greeting, glides into the reply's
    // working slot when he sends, and dissolves when the first word lands. Not with reduced
    // motion, not in rooms, and not when the working mark is Material's indicator.
    val journey = remember(conversation.id) { OrbJourney() }
    val journeyStill = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
    val journeyOn = roomRoster == null && !journeyStill && settings.displaySetting.useAppIconStyleLoadingIndicator
    val greeting = showsEmptyChatGreeting(loading, conversationLoaded, conversation.messageNodes.isEmpty())
    var wasGreeting by remember(conversation.id) { mutableStateOf(greeting) }
    val firstWordLanded by rememberUpdatedState(lastStreamsText)
    LaunchedEffect(greeting) {
        val armed = orbJourneyArmed(
            wasGreeting = wasGreeting,
            greeting = greeting,
            enabled = journeyOn,
            heroPlaced = journey.heroRect != null,
        )
        wasGreeting = greeting
        if (!armed) return@LaunchedEffect
        // Only a send carries the orb: the turn starts as the greeting goes (either may come a
        // moment first). The greeting leaving for any other reason (another chat) does nothing.
        kotlinx.coroutines.withTimeoutOrNull(ORB_SEND_WAIT_MS) { snapshotFlow { loadingState }.first { it } }
            ?: return@LaunchedEffect
        journey.fly(firstWordLanded = { firstWordLanded })
    }
    // Each turn's slot is its own (forgotten when the turn ends); when its first word lands, the
    // slot's orb dissolves in place (the flight handles a word that lands while it is in the air).
    LaunchedEffect(loading) {
        if (!loading) journey.forgetSlot()
    }
    LaunchedEffect(loading, lastStreamsText) {
        if (journeyOn && loading && lastStreamsText && journey.slotSeen && journey.phase == OrbJourneyPhase.IDLE) {
            journey.dissolveAtSlot()
        }
    }

    // Share a reply as a Clay image card (the message menu's "Share as image").
    val shareContext = LocalContext.current
    val shareDensity = LocalDensity.current
    val shareToaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    val shareFailed = stringResource(R.string.export_image_failed)
    val shareReplyImage: (UIMessage) -> Unit = remember(conversation.id, scope) {
        { reply: UIMessage ->
            val current = latestConversation
            val now = latestSettings
            scope.launch {
                shareReplyCard(
                    context = shareContext,
                    scope = scope,
                    density = shareDensity,
                    settings = now,
                    reply = reply,
                    question = me.rerere.rikkahub.ui.components.message.shareCardQuestion(current.currentMessages, reply.id),
                    modelName = reply.modelId?.let { now.findModelById(it) }
                        ?.let { model -> model.displayName.ifBlank { model.modelId } },
                ).onFailure { shareToaster.show(shareFailed, type = com.dokar.sonner.ToastType.Error) }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .orbJourneyFrame(journey),
    ) {
        // 自动滚动到底部
        if (settings.displaySetting.enableAutoScroll) {
            // Coming to rest at the end (or the pin letting go there) resumes following. Not the
            // following flag itself: a jump that pauses it at the end must not be undone at once.
            LaunchedEffect(state, conversation.id) {
                snapshotFlow {
                    (!state.isScrollInProgress && state.layoutInfo.visibleItemsInfo.isAtBottom()) to follow.pinned
                }.collect { (atRestAtEnd, _) ->
                    if (atRestAtEnd && !follow.following) follow.onReachedBottom(answerOverflows = pinRoomPx == 0)
                }
            }
        }
        // The turn's end: wait for the reply's last words, give the buttons and stats their beat,
        // say so (the done haptic belongs there), and keep following a moment for the buttons.
        val latestOnReplySettled by rememberUpdatedState(onReplySettled)
        LaunchedEffect(loading) {
            if (loading) {
                wasLoadingForFinish = true
                replySettling = false
                return@LaunchedEffect
            }
            if (!wasLoadingForFinish) return@LaunchedEffect
            wasLoadingForFinish = false
            // Only a reply that was being followed is followed through its finish; a pinned one
            // keeps its question where it is.
            settleFollows = follow.following
            replySettling = true
            kotlinx.coroutines.withTimeoutOrNull(REPLY_REVEAL_WAIT_MS) {
                snapshotFlow { lastReplyRevealed }.first { it }
            }
            delay(REPLY_FINISH_BEAT_MS)
            latestOnReplySettled()
            delay(REPLY_FOLLOW_TAIL_MS)
            replySettling = false
            settleFollows = false
        }
        // While a reply is written (and through its finish beat) the list glides after it: no
        // per-frame jump, no re-measure while nothing grows; his drag cancels it at once.
        val gliding by rememberFollowGlide(
            state = state,
            active = settings.displaySetting.enableAutoScroll && follow.following &&
                (loading || (replySettling && settleFollows)),
        )
        // His own scrolling, not the glide's: the message jumper answers to this.
        val userScrolling by remember(state) { derivedStateOf { state.isScrollInProgress && !gliding } }

        // A new reply is followed again, wherever the user had scrolled. Only a reply that
        // STARTS counts: this list is recreated when the outline closes, mid-reply.
        val pinEnabled = settings.displaySetting.enableAutoScroll && settings.displaySetting.pinQuestionOnSend
        LaunchedEffect(loadingState) {
            val starting = loadingState && !wasLoadingForPin
            wasLoadingForPin = loadingState
            follow.onLoadingChanged(loadingState)
            if (!loadingState) {
                // The turn is over: the question no longer holds the list (the room below stays,
                // so nothing jumps); reaching the bottom follows again.
                follow.onTurnEnded()
                return@LaunchedEffect
            }
            if (!starting || !pinEnabled) return@LaunchedEffect
            // Only a NEW question pins: the send appends it a moment after the turn starts, and
            // an approval or a Continue starts a turn with no new question (nothing to pin).
            // An aside's line is never a question.
            val questions = { displayGroupsLatest.filterNot { me.rerere.rikkahub.room.RoomAside.isLine(it.displayMessage) } }
            val before = lastUserGroupId(questions().map { it.id to it.displayMessage.role })
            val asked = kotlinx.coroutines.withTimeoutOrNull(PIN_WAIT_MS) {
                snapshotFlow { lastUserGroupId(questions().map { it.id to it.displayMessage.role }) }
                    .first { it != null && it != before }
            } ?: return@LaunchedEffect
            // The question moves to the top; the spacer below the last message makes the room
            // for it, and shrinks as the answer fills the screen.
            follow.onPinQuestion()
            pinGroupId = asked
            pinSpacerPx = state.layoutInfo.viewportSize.height
            pinRoomPx = pinSpacerPx
            androidx.compose.runtime.withFrameNanos { }
            val index = displayGroupsLatest.indexOfFirst { it.id == asked }
            if (index >= 0) {
                try {
                    state.animateScrollToItem(index)
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Another scroll cut the move short (the send's own jump to the end lands about
                    // 100 ms in): the question still goes to the top, unless he dragged it away.
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    snapshotFlow { state.isScrollInProgress }.first { !it }
                    val now = displayGroupsLatest.indexOfFirst { it.id == asked }
                    if (follow.pinned && now >= 0) state.requestScrollToItem(now)
                }
            }
        }
        // A pinned question that went away (deleted, another branch) frees its room.
        LaunchedEffect(displayGroups, pinGroupId) {
            val pinned = pinGroupId ?: return@LaunchedEffect
            if (displayGroups.none { it.id == pinned }) {
                pinGroupId = null
                pinSpacerPx = 0
            }
        }
        // Keeps the room under a pinned question exactly what the screen needs: as the answer
        // grows the spacer shrinks by as much, so nothing moves; once the answer is taller than
        // the screen the spacer is gone. While the pin holds it carries some slack, and a question
        // that slid down anyway is put back once (see PinHoldEffect).
        PinHoldEffect(
            state = state,
            pinKey = pinGroupId,
            spacerKey = ScrollBottomKey,
            follow = follow,
            slackPx = with(density) { PIN_SLACK.roundToPx() },
        ) { room, slack ->
            pinRoomPx = room
            pinSlackPx = slack
            if (room + slack != pinSpacerPx) pinSpacerPx = room + slack
        }

        // The composer growing while the user sits at the bottom keeps the last message in view.
        val bottomInsetPx = with(density) { innerPadding.calculateBottomPadding().roundToPx() }
        LaunchedEffect(bottomInsetPx) {
            if (follow.following && displayGroupsLatest.isNotEmpty()) {
                state.requestScrollToItem(displayGroupsLatest.lastIndex + 10)
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state) {
            // Arm on scroll START and disarm only after the STOP grace
            // period. The old shape disarmed after 1.5 s WHILE still scrolling, so any
            // drag/fling longer than that left the jumper permanently hidden. The follow glide
            // is not his scrolling: it must not bring the jumper up after every streamed line.
            snapshotFlow { userScrolling }.collectLatest { scrolling ->
                if (scrolling) {
                    isRecentScroll = true
                } else if (isRecentScroll) {
                    delay(1500)
                    isRecentScroll = false
                }
            }
        }

        // Groups that arrive while this chat is open (not the ones it opened with) get an entrance.
        val knownGroupIds = remember(conversation.id) { HashSet<Uuid>() }
        val freshGroupIds = remember(conversation.id) { HashSet<Uuid>() }
        val listReducedMotion = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
        if (conversationLoaded) {
            freshGroupIds += newGroupIds(known = knownGroupIds, current = displayGroups.map { it.id })
            displayGroups.forEach { knownGroupIds += it.id }
        }
        // The top fade: over a wallpaper it masks the text in an offscreen layer; on the plain
        // page a scrim in the page colour does the same with no extra layer per frame. The same
        // scrim makes the well the floating controls sit in (see FloatingControlsWell).
        val fadeAssistant = settings.getCurrentAssistant()
        val fadeWallpaper = resolveWallpaper(conversation.wallpaper, fadeAssistant.useGradientBackground, fadeAssistant.background)
        val topFadeScrim = if (topFadeNeedsLayer(fadeWallpaper)) null else MaterialTheme.colorScheme.background
        androidx.compose.runtime.CompositionLocalProvider(
            me.rerere.rikkahub.ui.components.message.LocalShareReplyImage provides shareReplyImage,
            me.rerere.rikkahub.ui.components.room.LocalRoomAgreements provides roomAgreements,
            me.rerere.rikkahub.ui.components.room.LocalRoomMindChanges provides roomMindChanges,
        ) {
        ChatFontProvider(displaySetting = settings.displaySetting) {
            val today = rememberChatToday()
            val separatorDates = remember(displayGroups, today) {
                dateSeparatorDates(
                    displayGroups.map {
                        it.displayMessage.createdAt.toJavaLocalDateTime().toLocalDate()
                    }
                )
            }
            // Rooms (C3): an aside's line, one quiet centred line; "open" goes back into the aside.
            val asideSeparator = stringResource(R.string.room_list_separator)
            val asideLine: @Composable (UIMessage, Modifier) -> Unit = { line, lineModifier ->
                val actions = me.rerere.rikkahub.ui.components.room.LocalRoomActions.current
                // An aside deleted since keeps its line, without "open".
                val aside = me.rerere.rikkahub.room.RoomAside.asideOf(line)?.takeIf { it !in actions?.goneAsides.orEmpty() }
                val openAside = actions?.openAside
                me.rerere.rikkahub.ui.components.room.RoomAsideLine(
                    together = me.rerere.rikkahub.room.RoomAside.names(
                        me.rerere.rikkahub.room.RoomAside.membersOf(line).mapNotNull { assistantById[it]?.name },
                        asideSeparator,
                    ),
                    result = me.rerere.rikkahub.room.RoomAside.resultOf(line),
                    onOpen = if (aside != null && openAside != null) ({ openAside(aside) }) else null,
                    modifier = lineModifier,
                )
            }
            // The lines that end the chat come after the round's closing line, which belongs to
            // the replies above them.
            val asideTail = if (roomClosing == null) {
                0
            } else {
                displayGroups.asReversed().takeWhile { me.rerere.rikkahub.room.RoomAside.isLine(it.displayMessage) }.size
            }
            val listedGroups = if (asideTail == 0) displayGroups else displayGroups.subList(0, displayGroups.size - asideTail)
            LazyColumn(
                state = state,
                contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp) + innerPadding.only(bottom = true),
                horizontalAlignment = Alignment.CenterHorizontally,
                // No uniform gap: a reply sits close under its question and the next question
                // stands further off (turnGap), so the chat reads in turns.
                modifier = Modifier
                    // One outer width policy shared with the composer; bounded before
                    // filling so wide screens actually constrain the message column.
                    .fillMaxHeight()
                    .chatColumnWidth()
                    .align(Alignment.Center)
                    .hazeSource(state = hazeState)
                    .padding(innerPadding.only(top = true))
                    .topEdgeFade(24.dp, scrim = topFadeScrim)
                    .nestedScroll(followConnection),
            ) {
            itemsIndexed(
                items = listedGroups,
                key = { _, group -> group.id },
                // A user bubble is recycled for a user bubble, a reply for a reply, on fast flings.
                contentType = { _, group -> group.terminalNode.currentMessage.role },
            ) { index, group ->
                val node = group.terminalNode
                val newRepliesHere = newReplies != null && group.nodes.any { it.id == newReplies.nodeId }
                // Rooms: a member's messages one after another, moments apart, are one run: its
                // face and name show on the first only. Anything shown between two of them (a fold
                // row, a folded message, a date line, the new-replies line, a vote's tally or the
                // round's standing under the one above) starts a new run.
                val roomRun = if (roomRoster == null) {
                    me.rerere.rikkahub.ui.components.room.RoomRun.NONE
                } else {
                    val previousGroup = displayGroups.getOrNull(index - 1)
                    me.rerere.rikkahub.ui.components.room.roomRunOf(
                        previous = previousGroup?.displayMessage,
                        current = group.displayMessage,
                        between = me.rerere.rikkahub.ui.components.room.RoomBetween(
                            foldRow = threadDecor.getOrNull(index)?.foldHeader != null,
                            previousFolded = threadDecor.getOrNull(index - 1)?.folded == true,
                            dateLine = separatorDates[index] != null || briefTurns.getOrNull(index) != null,
                            newReplies = newRepliesHere,
                            cardUnderPrevious = previousGroup?.terminalNode?.currentMessage?.id?.toString()
                                ?.let { it in decideTallies } == true ||
                                (roomStanding != null && roomStandingAt >= 0 && roomStandingAt == index - 1),
                        ),
                    )
                }
                val roomContinuation = roomRun == me.rerere.rikkahub.ui.components.room.RoomRun.FOLLOWS
                // A message that arrives while the chat is open rises 20dp as it fades in; one
                // scrolled into view, or there when the chat opened, just appears.
                val rise = remember(group.id) {
                    androidx.compose.animation.core.Animatable(if (group.id in freshGroupIds && !listReducedMotion) 0f else 1f)
                }
                LaunchedEffect(group.id) {
                    if (rise.value < 1f) {
                        freshGroupIds.remove(group.id)
                        rise.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 500f))
                    }
                }
                val decor = threadDecor.getOrNull(index)
                val askedInk = decor?.askedBy?.let { roomRoster?.peer(it)?.ink?.ink }
                val replierInk = if (askedInk != null) roomRoster?.peer(group.displayMessage.speakerId)?.ink?.ink else null
                // New groups ease in instead of popping; rows never slide over one another.
                Column(
                    modifier = Modifier
                        .chatRowAnimation(this)
                        .graphicsLayer { translationY = (1f - rise.value) * 20.dp.toPx() }
                        .then(
                            if (decor?.folded == true) {
                                Modifier
                            } else {
                                Modifier.then(
                                    with(me.rerere.rikkahub.ui.components.room.RoomThreadConnector) {
                                        Modifier.connector(askedInk, replierInk)
                                    }
                                )
                            }
                        )
                        .padding(
                            top = if (decor?.folded == true) {
                                0.dp
                            } else if (askedInk != null) {
                                HANDOFF_GAP
                            } else if (roomContinuation) {
                                ROOM_CONTINUATION_GAP
                            } else {
                                turnGap(
                                    previous = displayGroups.getOrNull(index - 1)?.displayMessage?.role,
                                    current = group.displayMessage.role,
                                )
                            },
                        )
                ) {
                    if (newReplies != null && newRepliesHere) {
                        NewRepliesDivider(count = newReplies.count)
                    }
                    decor?.foldHeader?.let { talk ->
                        if (roomRoster != null) {
                            val held = talk.live || talk.pinned
                            val open = held || sideTalkOpened[talk.key] == true
                            me.rerere.rikkahub.ui.components.room.SideTalkRow(
                                talk = talk,
                                roster = roomRoster,
                                open = open,
                                live = talk.live,
                                onToggle = { if (!held) sideTalkOpened[talk.key] = !open },
                            )
                        }
                    }
                    // A brief's divider carries its own day, so it stands in for the date pill.
                    val briefTurn = briefTurns.getOrNull(index)
                    if (decor?.folded != true && briefTurn != null) {
                        DailyBriefDivider(
                            day = briefTurn.createdAt.toJavaLocalDateTime().toLocalDate(),
                            modifier = Modifier.testTag("chat-brief:${group.id}"),
                        )
                    } else if (decor?.folded != true) separatorDates[index]?.let { date ->
                        ChatDateSeparator(
                            date = date,
                            today = today,
                            modifier = Modifier.testTag("chat-date:${group.id}"),
                        )
                    }
                    if (me.rerere.rikkahub.room.RoomAside.isLine(group.displayMessage)) {
                        asideLine(group.displayMessage, Modifier)
                    } else if (decor?.folded != true) ListSelectableItem(
                        key = group.id,
                        onSelectChange = {
                            if (group.nodes.any { it.id !in selectedItems }) {
                                selectedItems.addAll(group.nodes.map { it.id }.filterNot(selectedItems::contains))
                            } else {
                                selectedItems.removeAll(group.nodes.map { it.id }.toSet())
                            }
                        },
                        selectedKeys = selectedItems,
                        enabled = selecting,
                    ) {
                        val replySpeaker = if (onReplyTo == null) {
                            null
                        } else {
                            swipeReplyPeer(node.currentMessage, roomRoster, roomPresence.streamingMessageIds)
                        }
                        me.rerere.rikkahub.ui.components.room.SwipeToReply(
                            enabled = replySpeaker != null,
                            label = replySpeaker?.let { androidx.compose.ui.res.stringResource(R.string.room_reply_to, it.name) }.orEmpty(),
                            ink = replySpeaker?.ink?.ink ?: androidx.compose.ui.graphics.Color.Unspecified,
                            onReply = { onReplyTo?.invoke(node.currentMessage) },
                        ) {
                        val messageModel = node.currentMessage.modelId?.let(modelById::get)
                        // Rooms: a held reply shown at its turn types in (it is not streaming).
                        val typingIn = roomRoster != null && node.currentMessage.id in roomPresence.typingIn
                        // Rooms: every member still writing shows its own live face.
                        val messageLoading = if (roomRoster != null) {
                            loading && node.currentMessage.id in roomPresence.streamingMessageIds && !typingIn
                        } else {
                            loading && node.id == lastMessageNodeId
                        }
                        val chatMessage: @Composable () -> Unit = {
                        ChatMessage(
                            node = node,
                            displayMessage = group.displayMessage,
                            model = messageModel,
                            assistant = assistantFor(node.currentMessage),
                            loading = messageLoading,
                            // Un-narrowed: whether ANY generation is running in this
                            // conversation, not just one targeting this message - the
                            // rerun button in an older message's tool-call sheet must stay
                            // hidden while a newer message is still streaming.
                            generationActive = loading,
                            onRegenerate = {
                                onRegenerate(node.currentMessage)
                            },
                            onRegenerateWithModel = onRegenerateWithModel?.let { callback ->
                                { modelId -> callback(node.currentMessage, modelId) }
                            },
                            onEdit = {
                                onEdit(node.currentMessage)
                            },
                            onAskPanel = {
                                onAskPanel(node.currentMessage)
                            },
                            onFork = {
                                onForkMessage(node.currentMessage)
                            },
                            onDelete = {
                                onDelete(node.currentMessage)
                            },
                            onShare = {
                                selecting = true  // 使用 CoroutineScope 延迟状态更新
                                selectedItems.clear()
                                // Starts with the tapped message; "Select all" in the bar takes the rest.
                                selectedItems.addAll(shareSelection(node.id))
                            },
                            onUpdate = {
                                onUpdateMessage(it)
                            },
                            isFavorite = node.isFavorite,
                            onToggleFavorite = {
                                onToggleFavorite?.invoke(node)
                            },
                            onTranslate = onTranslate,
                            onClearTranslation = onClearTranslation,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onRerunTool = onRerunTool,
                            onRememberMessage = onRememberMessage,
                            lastMessage = node.id == lastMessageNodeId,
                            onContinue = onContinue.takeIf { node.id == lastMessageNodeId },
                            onScheduleIt = onScheduleIt.takeIf { node.id == lastMessageNodeId },
                            previousModelId = replyModelsBefore.getOrNull(index),
                            // The last reply says when its last word is on screen: the turn's
                            // finish beat (live line, follow, done signal) waits for that.
                            onRevealChange = if (node.id == lastMessageNodeId) {
                                { complete -> lastReplyRevealed = complete }
                            } else {
                                null
                            },
                            typingIn = typingIn,
                        )
                        }
                        // Rooms: a long chime-in, hand-off or team step folds at about eight
                        // lines ("Show all"), from its first word; the host's answer never folds,
                        // nor does a lone dissent.
                        val dissents = group.displayMessage.id in roomDissents
                        val roomFold: @Composable () -> Unit = {
                            me.rerere.rikkahub.ui.components.room.RoomReplyFold(
                                enabled = me.rerere.rikkahub.ui.components.room.roomReplyFolds(group.displayMessage) && !dissents,
                                key = group.displayMessage.id,
                                maxHeight = roomFoldHeight,
                                live = messageLoading || typingIn || group.displayMessage.finishedAt == null,
                                content = chatMessage,
                            )
                        }
                        // Rooms: a member's message sits beside the gutter that holds its face (a
                        // group chat); the model is long-press info on the face or the name.
                        val roomSpeaker = group.displayMessage
                            .takeIf { roomRoster != null && it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
                            ?.let { roomRoster?.peer(it.speakerId) }
                        if (roomRoster != null && roomSpeaker != null) {
                            val modelLine = remember(messageModel) {
                                messageModel?.let {
                                    me.rerere.rikkahub.ui.components.room.ModelFamily.headerLine(
                                        me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId),
                                        it.modelId,
                                    )
                                }
                            }
                            me.rerere.rikkahub.ui.components.room.RoomRunRow(
                                speaker = roomSpeaker,
                                head = roomRun == me.rerere.rikkahub.ui.components.room.RoomRun.HEAD &&
                                    !group.displayMessage.parts.isEmptyUIMessage(),
                                working = messageLoading || typingIn,
                                answering = me.rerere.rikkahub.ui.components.room.RoomThread.asker(group.displayMessage)
                                    ?.let { roomRoster.peer(it) },
                                modelLine = modelLine,
                                dissents = dissents,
                                content = roomFold,
                            )
                        } else if (roomRoster != null && group.displayMessage.role == me.rerere.ai.core.MessageRole.ASSISTANT) {
                            // Someone no longer in the room (taken out, or deleted): the same
                            // gutter, empty, and its name at the top of its run.
                            me.rerere.rikkahub.ui.components.room.RoomFormerRunRow(
                                name = assistantFor(group.displayMessage)?.name?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.room_former_member),
                                head = roomRun == me.rerere.rikkahub.ui.components.room.RoomRun.HEAD &&
                                    !group.displayMessage.parts.isEmptyUIMessage(),
                                content = roomFold,
                            )
                        } else if (roomRoster != null) {
                            roomFold()
                        } else {
                            chatMessage()
                        }
                        }
                    }
                    // M7e - the end of a room's blind vote: the tally, and the owner's pick.
                    if (decor?.folded != true) decideTallies[node.currentMessage.id.toString()]?.let { tally ->
                        me.rerere.rikkahub.ui.components.room.DecideTallyCard(
                            tally = tally,
                            conversationId = conversation.id.toString(),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    // Rooms: where the round left things ("Agreed · Disputed · Waiting on").
                    if (roomRoster != null && roomStanding != null && index == roomStandingAt && decor?.folded != true) {
                        me.rerere.rikkahub.ui.components.room.RoomStandingStrip(
                            agreed = roomStanding.agreed,
                            disputed = roomStanding.disputed,
                            open = roomStanding.open,
                            roster = roomRoster,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
            }

            // Rooms: the round settled: "Settled · Rex and Axon agree · 38s", Sum up, Decide.
            if (roomRoster != null && roomClosing != null) {
                item(key = "RoomClosing") {
                    val actions = me.rerere.rikkahub.ui.components.room.LocalRoomActions.current
                    val disagree = conversation.roomConfig.standing
                        ?.takeIf { it.anchorId == roomClosing.anchorId.toString() }
                        ?.disagrees == true
                    me.rerere.rikkahub.ui.components.room.RoomClosingLine(
                        summary = roomClosing,
                        roster = roomRoster,
                        // Hear X out only while X is still in the room.
                        chips = roomClosing.chips(disagreement = disagree, members = roomRoster.members.map { it.id }).filter {
                            when (it) {
                                me.rerere.rikkahub.room.RoomClosingChip.SUM_UP -> actions?.sumUp != null
                                me.rerere.rikkahub.room.RoomClosingChip.HEAR_OUT -> actions?.hearOut != null
                                me.rerere.rikkahub.room.RoomClosingChip.DECIDE -> true
                            }
                        },
                        onChip = { chip ->
                            when (chip) {
                                me.rerere.rikkahub.room.RoomClosingChip.SUM_UP -> {
                                    roomSumUpAsked = roomClosing.anchorId.toString()
                                    actions?.sumUp?.invoke()
                                }
                                // A blind vote on the same question: Decide armed, the question in the composer; he sends it.
                                me.rerere.rikkahub.room.RoomClosingChip.DECIDE -> onRoomDecide(
                                    me.rerere.rikkahub.room.RoomText.readdress(
                                        draft = roomClosing.question,
                                        members = roomRoster.members.map { it.id },
                                        names = roomRoster.members.associate { it.id to it.name },
                                        recipient = null,
                                    ),
                                )
                                // "Hear X out": sent at once, as his own message.
                                me.rerere.rikkahub.room.RoomClosingChip.HEAR_OUT ->
                                    roomClosing.dissenter?.let { actions?.hearOut?.invoke(it) }
                            }
                        },
                        modifier = Modifier
                            .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                            .padding(top = 12.dp),
                        roundLine = roomRoundLine,
                    )
                }
            }
            // Rooms (C3): the asides' lines posted since the round settled, under its closing line.
            if (asideTail > 0) {
                items(items = displayGroups.takeLast(asideTail), key = { it.id }) { group ->
                    asideLine(group.displayMessage, Modifier.padding(top = 10.dp))
                }
            }

            if (!loading && conversationLoaded && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                    )
                }
            }

            // Rooms (C3): an aside of one holds only its hidden note at first; say who to ask.
            if (!greeting && !loading && conversationLoaded && roomRoster == null &&
                conversation.roomConfig.asideOf != null && displayGroups.isEmpty()
            ) {
                item(key = "AsideEmpty") {
                    val host = conversation.roomHostId ?: conversation.assistantId
                    me.rerere.rikkahub.ui.components.room.RoomAsideEmpty(
                        together = me.rerere.rikkahub.room.RoomAside.names(
                            me.rerere.rikkahub.room.RoomScheduler.members(host, conversation.participants)
                                .mapNotNull { assistantById[it]?.name },
                            asideSeparator,
                        ),
                        modifier = Modifier.padding(top = 48.dp),
                    )
                }
            }

            // A brand-new chat greets the owner by name under the breathing orb, at the optical
            // centre, with up to three starters (one from his own ideas when he has some).
            if (greeting) {
                item(key = "EmptyState") {
                    // Rooms: who is in the room; a tap on someone addresses them.
                    if (roomRoster != null) {
                        me.rerere.rikkahub.ui.components.room.RoomHero(
                            roster = roomRoster,
                            showStarters = !composerHasText,
                            onStarter = onClickStarterPrompt,
                            modifier = Modifier
                                .fillMaxWidth()
                                .fillParentMaxHeight(1f),
                        )
                    } else Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .fillParentMaxHeight(1f)
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // The optical centre, a little above the middle (38% from the top).
                        Spacer(Modifier.weight(0.38f))
                        Column(
                            modifier = Modifier.widthIn(max = 360.dp),
                            horizontalAlignment = Alignment.Start,
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            // Axon's mark, as Claude shows its spark: the same orb that will carry
                            // the reply. It sits on the one left edge with the greeting.
                            me.rerere.rikkahub.ui.overlay.AxonOrb(
                                state = me.rerere.rikkahub.ui.overlay.OrbState.IDLE,
                                size = JourneyOrbSize,
                                breathing = true,
                                modifier = Modifier
                                    .padding(start = 12.dp)
                                    .onGloballyPositioned { journey.placeHero(it) },
                            )
                            // One left edge: the greeting starts where the suggestion icons do.
                            NamedGreeting(
                                name = settings.displaySetting.userNickname
                                    .ifBlank { stringResource(R.string.user_default_name) },
                                style = MaterialTheme.typography.headlineMedium.copy(fontSize = 32.sp, lineHeight = 40.sp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Start,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp),
                            )
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                // U7 - what waits, is due or runs comes first, in the suggestions' places.
                                startRows.forEach { row ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .clip(MaterialTheme.shapes.small)
                                            .clickable { onOpenStartRow(row) }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        if (row.kind == StartRow.Kind.WAITING) {
                                            me.rerere.rikkahub.ui.overlay.AxonOrb(
                                                state = me.rerere.rikkahub.ui.overlay.OrbState.NEEDS_YOU,
                                                size = 18.dp,
                                            )
                                        } else {
                                            Icon(
                                                imageVector = if (row.kind == StartRow.Kind.DUE) HugeIcons.Task01 else HugeIcons.Loading03,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        Text(
                                            text = row.text,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                // One of his own active ideas leads the starters: a local read of
                                // his idea memories, no model call. A new one each day.
                                val ideaMemory = org.koin.compose.koinInject<me.rerere.rikkahub.data.ai.memory.ideas.IdeaMemory>()
                                val idea by androidx.compose.runtime.produceState<String?>(initialValue = null, ideaMemory) {
                                    value = try {
                                        pickIdeaStarter(
                                            ideas = ideaMemory.ideas(me.rerere.rikkahub.data.ai.memory.ideas.IdeaStatus.ACTIVE).map { it.text },
                                            epochDay = java.time.LocalDate.now().toEpochDay(),
                                        )
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        android.util.Log.w(TAG, "no idea starter", e)
                                        null
                                    }
                                }
                                // Hide the starters while the composer
                                // already holds a draft (a tap would have replaced it).
                                val starterPrompts = if (composerHasText) {
                                    emptyList()
                                } else {
                                    emptyChatStarters(
                                        idea = idea?.let {
                                            EmptyStarter(
                                                label = it,
                                                prompt = stringResource(R.string.chat_starter_idea_prompt, it),
                                                icon = HugeIcons.Idea01,
                                            )
                                        },
                                        generic = listOf(
                                            stringResource(R.string.chat_starter_prompt_1),
                                            stringResource(R.string.chat_starter_prompt_2),
                                            stringResource(R.string.chat_starter_prompt_3),
                                        ).mapIndexed { index, prompt -> EmptyStarter(label = prompt, prompt = prompt, icon = starterIcon(index)) },
                                        room = MAX_START_ROWS - startRows.size,
                                    )
                                }
                                val starterReducedMotion = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
                                starterPrompts.forEachIndexed { index, starter ->
                                    // Each row rises in a beat after the one above it.
                                    androidx.compose.runtime.key(starter.prompt) {
                                    val appear = remember { androidx.compose.animation.core.Animatable(if (starterReducedMotion) 1f else 0f) }
                                    LaunchedEffect(Unit) {
                                        delay(index * 40L)
                                        appear.animateTo(1f, tween(220, easing = androidx.compose.animation.core.FastOutSlowInEasing))
                                    }
                                    // A quiet row with an icon, not a pill: the empty chat stays calm.
                                    Row(
                                        modifier = Modifier
                                            .graphicsLayer {
                                                alpha = appear.value
                                                translationY = (1f - appear.value) * 6.dp.toPx()
                                            }
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .clip(MaterialTheme.shapes.small)
                                            .clickable { onClickStarterPrompt(starter.prompt) }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Icon(
                                            imageVector = starter.icon,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                        Text(
                                            text = starter.label,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 2,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                    }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.weight(0.62f))
                    }
                }
            }

            // The loader yields to the in-text caret once text streams (lastStreamsText, above).
            // Rooms: "Picking who answers…", and who is working with nothing on screen yet.
            if (roomRoster != null && roomPresence.showsLiveTray()) {
                item("RoomLiveTray") {
                    me.rerere.rikkahub.ui.components.room.RoomLiveTray(
                        roster = roomRoster,
                        presence = roomPresence,
                        social = roomSocial,
                        modifier = Modifier
                            .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                            .padding(top = 16.dp),
                    )
                }
            }
            if (roomRoster != null && roomPresence.continueOffer && onRoomContinue != null) {
                item("RoomHopCap") {
                    me.rerere.rikkahub.ui.components.room.RoomHopCapRow(
                        onContinue = onRoomContinue,
                        onStop = { onRoomStop?.invoke() },
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
            if (loading && !lastStreamsText) {
                item(LoadingIndicatorKey) {
                    Row(
                        // Fades in and out so the first words take its place without a jump.
                        modifier = Modifier
                            .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // The working slot the greeting's orb glides into; its own orb hides while
                        // the journey's stands in for it.
                        RabbitLoadingIndicator(
                            modifier = Modifier
                                .size(JourneySlotSize)
                                .onGloballyPositioned { journey.placeSlot(it) }
                                .graphicsLayer { alpha = if (journey.hidesSlot) 0f else 1f }
                        )
                        AnimatedVisibility(
                            visible = processingStatus != null,
                        ) {
                            Text(
                                text = processingStatus ?: "",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            // U8b - a failed reply's card sits in the chat, under the reply it belongs to.
            if (replyErrors.isNotEmpty()) {
                item(ReplyErrorsKey) {
                    Column(
                        modifier = Modifier
                            .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                            .padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        replyErrors.forEach { error ->
                            me.rerere.rikkahub.ui.components.ui.ErrorCard(
                                error = error,
                                onDismiss = { onDismissError(error.id) },
                            )
                        }
                    }
                }
            }
            val health = streamHealth
            // The live line stays until the reply's last word is on screen, then leaves with the
            // finish beat (it used to vanish when the network ended, mid-reveal).
            if (health != null && settings.displaySetting.showTokenUsage && (loading || (replySettling && !lastReplyRevealed))) {
                item(StreamHealthKey) {
                    me.rerere.rikkahub.ui.components.message.StreamHealthLine(
                        health = health,
                        modifier = Modifier
                            .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                            .padding(start = 4.dp, bottom = 4.dp),
                        // While the working orb still shows above, the line carries no second one.
                        leadingOrb = lastStreamsText,
                    )
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                val pinRoom = with(density) { pinSpacerPx.toDp() }
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp + pinRoom)
                )
            }
            }
        }
        }

        // The orb in the air between the greeting and the working slot (nothing while it rests).
        OrbJourneyOverlay(journey = journey, modifier = Modifier.fillMaxSize())

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Rooms (C4): the "Since you left" card over the top of the list (the composer stays
            // where it is); a tap opens the first new message (a folded one: its round's opener, else
            // the next row) and puts it away.
            me.rerere.rikkahub.ui.components.room.CatchUpCardSlot(
                card = roomCatchUpCard,
                roster = roomRoster,
                onOpen = { card ->
                    onRoomCatchUpDone()
                    val rowOf = HashMap<Uuid, Int>()
                    displayGroups.forEachIndexed { index, group -> group.nodes.forEach { rowOf.putIfAbsent(it.currentMessage.id, index) } }
                    val target = me.rerere.rikkahub.room.RoomCatchUp.rowFor(conversation.currentMessages, card.firstId, rowOf::containsKey)
                    val row = target?.let(rowOf::get) ?: -1
                    if (row >= 0) {
                        follow.onJump()
                        scope.launch { state.animateScrollToItem(row) }
                    }
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .chatColumnWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .zIndex(4f),
            )
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = floatingErrors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            AnimatedVisibility(
                visible = selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                ) {
                    // Phase 10 D4: localized tooltips + content descriptions (were hardcoded
                    // English strings and null contentDescriptions).
                    val clearSelectionLabel = stringResource(R.string.chat_selection_clear)
                    val selectAllLabel = stringResource(R.string.chat_selection_select_all)
                    val confirmLabel = stringResource(R.string.confirm)
                    Tooltip(
                        tooltip = {
                            Text(clearSelectionLabel)
                        }
                    ) {
                        IconButton(
                            onClick = {
                                selecting = false
                                selectedItems.clear()
                            }
                        ) {
                            Icon(HugeIcons.Cancel01, clearSelectionLabel)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(selectAllLabel)
                        }
                    ) {
                        IconButton(
                            onClick = {
                                val next = selectAllResult(selectedItems, conversation.messageNodes.map { it.id })
                                selectedItems.clear()
                                selectedItems.addAll(next)
                            }
                        ) {
                            Icon(HugeIcons.CheckList, selectAllLabel)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(confirmLabel)
                        }
                    ) {
                        FilledIconButton(
                            onClick = {
                                selecting = false
                                val messages = conversation.messageNodes.filter { it.id in selectedItems }
                                if (messages.isNotEmpty()) {
                                    showExportSheet = true
                                }
                            },
                            // Nothing picked, nothing to share: the tick waits instead of closing the bar.
                            enabled = selectedItems.isNotEmpty(),
                        ) {
                            Icon(HugeIcons.Tick01, confirmLabel)
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                // Only while the sheet shows: the filter walks the whole chat on every streamed tick.
                selectedMessages = if (showExportSheet) {
                    conversation.messageNodes.filter { it.id in selectedItems }.map { it.currentMessage }
                } else {
                    emptyList()
                },
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // Floating "jump to latest" pill: visible whenever the list is
            // scrolled up, carrying a count of rows that arrived since it appeared.
            // layoutInfo changes every frame while scrolling; reading it
            // directly in composition invalidated this scope per pixel
            // (FrequentlyChangingValue). derivedStateOf collapses it to the boolean.
            val showJumpDown by remember(state, captureProgress, conversation.id) {
                derivedStateOf {
                    val listInfo = state.layoutInfo
                    listInfo.totalItemsCount > 0 &&
                        !listInfo.visibleItemsInfo.isAtBottom() && !captureProgress
                }
            }
            // Counts messages that arrived since the pill showed (list rows counted spinners too).
            var itemsAtShow by remember { mutableStateOf(0) }
            LaunchedEffect(showJumpDown) {
                if (showJumpDown) itemsAtShow = displayGroupsLatest.size
            }
            // Same rule as the pill visibility: the count read happens in
            // the derived state, not in composition (FrequentlyChangingValue).
            val newSince by remember(state, showJumpDown) {
                derivedStateOf {
                    if (showJumpDown) {
                        (displayGroupsLatest.size - itemsAtShow).coerceAtLeast(0)
                    } else {
                        0
                    }
                }
            }
            // Nothing floating covers a reply's text: the pill and the jumper share one well above
            // the composer, where the text fades out under them (the pill sat on a reply's last
            // lines and the jumper on the right edge of the bubbles).
            val jumperShown = isRecentScroll && !userScrolling && settings.displaySetting.showMessageJumper && !captureProgress
            FloatingControlsWell(
                visible = showJumpDown || jumperShown,
                scrim = topFadeScrim,
                modifier = Modifier.align(Alignment.BottomCenter),
            )

            // 消息快速跳转
            MessageJumper(
                show = jumperShown,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state,
                onJumpBack = follow::onJump,
            )

            val jumpHaptics = LocalHapticFeedback.current
            // The pill glides in and out (it used to pop), and its count rolls; with reduced
            // motion it just appears.
            AnimatedVisibility(
                visible = showJumpDown,
                enter = if (listReducedMotion) {
                    androidx.compose.animation.EnterTransition.None
                } else {
                    fadeIn(tween(150)) + scaleIn(initialScale = 0.85f) + slideInVertically { it / 2 }
                },
                exit = if (listReducedMotion) {
                    androidx.compose.animation.ExitTransition.None
                } else {
                    fadeOut(tween(100)) + scaleOut(targetScale = 0.9f)
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp),
            ) {
                // AppCard, not a clickable Surface: a Surface puts its 48dp touch minimum inside
                // the modifier, so the shadow would be drawn around 48dp, not the pill.
                AppCard(
                    onClick = {
                        jumpHaptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentTick)
                        follow.onJumpToLatest()
                        scope.launch {
                            state.animateScrollToItem(state.layoutInfo.totalItemsCount - 1)
                        }
                    },
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        // In dark mode the soft shadow is only a hairline: a ring keeps the pill visible.
                        .border(1.dp, MaterialTheme.appSurfaces.cardBorder, CircleShape),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        // One plain arrow, as Claude draws it (a double chevron read as "collapse").
                        Icon(
                            imageVector = HugeIcons.ArrowDown02,
                            contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                            modifier = Modifier.size(18.dp),
                        )
                        androidx.compose.animation.AnimatedContent(
                            targetState = newSince,
                            transitionSpec = {
                                (slideInVertically(tween(120)) { it / 2 } + fadeIn(tween(120))) togetherWith fadeOut(tween(80))
                            },
                            label = "jumpCount",
                        ) { count ->
                            if (count > 0) {
                                Text(
                                    text = "+$count",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 提取包含搜索词的文本片段，确保匹配词在开头可见
 */
private fun extractMatchingSnippet(
    text: String,
    query: String
): String {
    if (query.isBlank()) {
        return text
    }

    val matchIndex = text.indexOf(query, ignoreCase = true)
    if (matchIndex == -1) {
        return text
    }

    // 直接从匹配词开始显示，确保匹配词在最前面
    val snippet = text.substring(matchIndex)

    // 只在前面有内容时添加省略号
    return if (matchIndex > 0) {
        "...$snippet"
    } else {
        snippet
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color,
    textColor: Color,
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    // Black-on-dark made the matched text unreadable in
                    // dark mode; the call site supplies onTertiaryContainer now.
                    color = textColor
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@Composable
private fun ChatListPreview(
    innerPadding: PaddingValues,
    searchQuery: String,
    conversation: Conversation,
    settings: Settings,
    hazeState: HazeState,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onJumpToMessage: (Int) -> Unit
) {
    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找
    // Keyed by the nodes list's reference: an in-place edit (same count, same last id) still
    // makes a new list, so it refreshes; the deep hash walked every message on every streamed tick.
    val filteredMessages = rememberByReference(conversation.messageNodes, searchQuery) {
        // App-written messages stay out of the preview too (see visibleInChat).
        val visible = conversation.messageNodes.mapIndexed { index, node -> index to node }
            .filterNot { (_, node) -> node.currentMessage.isAppWritten() }
        if (searchQuery.isBlank()) {
            visible
        } else {
            visible.filter { (_, node) -> node.currentMessage.toText().contains(searchQuery, ignoreCase = true) }
        }
    }

    Column(
        modifier = Modifier
            .padding(innerPadding.only(top = true))
            .fillMaxSize()
            .hazeSource(state = hazeState),
    ) {
        // 消息预览
        LazyColumn(
            contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp) + innerPadding.only(bottom = true),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(
                items = filteredMessages,
                key = { index, item -> item.second.id },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage
                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    // The paper-and-clay kit, as in the chat: his lines in the user bubble's colour.
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isUser) MaterialTheme.appSurfaces.userBubble else MaterialTheme.appSurfaces.raised,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable {
                                    onJumpToMessage(originalIndex)
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
                            val highlightTextColor = MaterialTheme.colorScheme.onTertiaryContainer
                            val highlightedText = remember(searchQuery, message, highlightColor, highlightTextColor) {
                                val fullText = message.toText().trim().ifBlank { "[...]" }
                                val messageText = extractMatchingSnippet(
                                    text = fullText,
                                    query = searchQuery
                                )
                                buildHighlightedText(
                                    text = messageText,
                                    query = searchQuery,
                                    highlightColor = highlightColor,
                                    textColor = highlightTextColor
                                )
                            }
                            Text(
                                text = highlightedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState,
    onJumpBack: () -> Unit = {},
) {
    val still = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
    AnimatedVisibility(
        visible = show,
        // In the bottom well beside the jump pill: at mid-height on the edge it sat over the
        // bubbles' text.
        modifier = Modifier
            .align(if (onLeft) Alignment.BottomStart else Alignment.BottomEnd)
            .padding(bottom = 10.dp),
        enter = if (still) {
            androidx.compose.animation.EnterTransition.None
        } else {
            slideInHorizontally(initialOffsetX = { if (onLeft) -it * 2 else it * 2 })
        },
        exit = if (still) {
            androidx.compose.animation.ExitTransition.None
        } else {
            slideOutHorizontally(targetOffsetX = { if (onLeft) -it * 2 else it * 2 })
        },
    ) {
        // One slim previous/next pill (44dp tap targets). Jumping to the latest message is the
        // "jump down" pill at the bottom, and the chat outline covers the top, so the old
        // four-button column (top / up / down / bottom) only covered the text.
        // A Clay card pill with the soft shadow, like the jump pill (it was a tonal M3 surface).
        Surface(
            modifier = Modifier
                .padding(6.dp)
                .softShadow(CircleShape),
            shape = CircleShape,
            color = MaterialTheme.appSurfaces.card,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    modifier = Modifier.size(44.dp),
                    onClick = {
                        onJumpBack()
                        scope.launch {
                            state.animateScrollToItem((state.firstVisibleItemIndex - 1).fastCoerceAtLeast(0))
                        }
                    },
                ) {
                    Icon(
                        imageVector = HugeIcons.ArrowUp01,
                        contentDescription = stringResource(R.string.chat_page_page_up),
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(
                    modifier = Modifier.size(44.dp),
                    onClick = {
                        scope.launch {
                            state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                        }
                    },
                ) {
                    Icon(
                        imageVector = HugeIcons.ArrowDown01,
                        contentDescription = stringResource(R.string.chat_page_page_down),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/** The empty-chat greeting shows for a chat that is really empty: loaded, with no reply coming. */
internal fun showsEmptyChatGreeting(loading: Boolean, loaded: Boolean, empty: Boolean): Boolean = !loading && loaded && empty

/** Whether the chat follows a streaming reply, decided by what the user did. */
class FollowState {
    var following by mutableStateOf(true)
        private set

    /** The new question sits at the top while its answer writes: no following the stream. */
    var pinned by mutableStateOf(false)
        private set

    /** During a pinned turn he dragged toward newer text: reaching the end of a long answer follows it. */
    private var draggedTowardNewer = false

    fun onUserDragTowardOlder() {
        following = false
        pinned = false
        draggedTowardNewer = false
    }

    fun onUserDragTowardNewer() {
        if (pinned) draggedTowardNewer = true
    }

    /**
     * The list came to rest at its end. A pinned turn keeps its question (the spacer holds the list
     * at its end, so that alone means nothing), unless the answer has grown past the screen and he
     * dragged down to its end: then the list follows the rest of it.
     */
    fun onReachedBottom(answerOverflows: Boolean = false) {
        if (!pinned) {
            following = true
        } else if (answerOverflows && draggedTowardNewer) {
            pinned = false
            following = true
            draggedTowardNewer = false
        }
    }

    fun onNewReply() { following = true }

    fun onJumpToLatest() {
        pinned = false
        following = true
        draggedTowardNewer = false
    }

    /** The question was moved to the top for its answer. */
    fun onPinQuestion() {
        pinned = true
        following = false
        draggedTowardNewer = false
    }

    /** The turn ended: the question no longer holds the list. */
    fun onTurnEnded() {
        pinned = false
        draggedTowardNewer = false
    }

    /** Search, the outline or paging moved to an earlier message: stay there. */
    fun onJump() { following = false }

    private var wasLoading = false

    /** A reply starting (not one already running) is followed again. */
    fun onLoadingChanged(loading: Boolean) {
        if (loading && !wasLoading) onNewReply()
        wasLoading = loading
    }
}

/** The list index of the newest question (the last user message), the one a new answer pins. */
internal fun pinnedQuestionIndex(roles: List<MessageRole>): Int? =
    roles.indexOfLast { it == MessageRole.USER }.takeIf { it >= 0 }

/** The newest question's group id, from (id, role) pairs in list order. */
internal fun lastUserGroupId(groups: List<Pair<Uuid, MessageRole>>): Uuid? =
    groups.lastOrNull { it.second == MessageRole.USER }?.first

/** How long a send may take to put its question in the list before the pin gives up. */
internal const val PIN_WAIT_MS = 4_000L

/** What Share in a message's menu selects first: that message alone. */
internal fun shareSelection(nodeId: kotlin.uuid.Uuid): List<kotlin.uuid.Uuid> = listOf(nodeId)

/** "Select all" in the share bar: every message, or none once every one already is. */
internal fun selectAllResult(selected: Collection<Uuid>, all: List<Uuid>): List<Uuid> {
    val chosen = selected.toSet()
    return if (all.isNotEmpty() && all.all { it in chosen }) emptyList() else all
}

/** Groups in [current] the list has not shown before; none on the first pass (the chat just opened). */
internal fun newGroupIds(known: Set<Uuid>, current: List<Uuid>): List<Uuid> =
    if (known.isEmpty()) emptyList() else current.filterNot { it in known }

/** The gap above a message: a reply sits close under its question, a new turn stands off. */
internal fun turnGap(previous: MessageRole?, current: MessageRole): androidx.compose.ui.unit.Dp = when {
    previous == null -> 0.dp
    previous == MessageRole.USER && current == MessageRole.ASSISTANT -> me.rerere.rikkahub.ui.theme.TurnSpacing.userToReply
    current == MessageRole.USER -> me.rerere.rikkahub.ui.theme.TurnSpacing.toNextTurn
    else -> me.rerere.rikkahub.ui.theme.TurnSpacing.default
}

private fun starterIcon(index: Int): androidx.compose.ui.graphics.vector.ImageVector = when (index) {
    0 -> HugeIcons.Sparkles
    1 -> HugeIcons.Link01
    else -> HugeIcons.Calendar03
}

/** One starter row on the empty chat: what it says, what a tap sends, and its icon. */
internal data class EmptyStarter(
    val label: String,
    val prompt: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

/**
 * The empty chat's starters in the [room] the live rows leave: his own idea first when there is
 * one (it takes the place of the most generic suggestion), then the usual suggestions.
 */
internal fun <T> emptyChatStarters(idea: T?, generic: List<T>, room: Int): List<T> {
    if (room <= 0) return emptyList()
    val rest = if (idea != null) generic.drop(1) else generic
    return (listOfNotNull(idea) + rest).take(room)
}

/** How many of his newest active ideas the empty chat rotates through, one a day. */
internal const val IDEA_STARTER_POOL = 5

/**
 * Today's idea starter from [ideas] (his active ideas, newest first): one of the newest few, a
 * different one each day ([epochDay]), as one line. Null when he has none.
 */
internal fun pickIdeaStarter(ideas: List<String>, epochDay: Long): String? {
    val pool = ideas.map { it.replace(Regex("""\s+"""), " ").trim() }.filter { it.isNotEmpty() }.take(IDEA_STARTER_POOL)
    if (pool.isEmpty()) return null
    return pool[Math.floorMod(epochDay, pool.size.toLong()).toInt()]
}

/**
 * For each message (role, model, in order), the model of the reply before it: what a reply
 * compares itself with to name a switch once. Null for the first reply.
 */
internal fun previousReplyModels(messages: List<Pair<MessageRole, Uuid?>>): List<Uuid?> {
    var last: Uuid? = null
    return messages.map { (role, model) ->
        val before = last
        if (role == MessageRole.ASSISTANT) last = model
        before
    }
}

/** How tall the well under the floating controls is, from the composer's edge. */
private val CONTROLS_WELL_HEIGHT = 84.dp

/**
 * The well the floating controls sit in: the page colour rising from the composer's edge, so text
 * fades out under the jump pill and the jumper instead of running beneath them. Only on the plain
 * page ([scrim] is null over a wallpaper, where a band of page colour would show).
 */
@Composable
private fun FloatingControlsWell(visible: Boolean, scrim: Color?, modifier: Modifier = Modifier) {
    if (scrim == null) return
    val still = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
    val shown by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (still) androidx.compose.animation.core.snap() else tween(180),
        label = "controlsWell",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(CONTROLS_WELL_HEIGHT)
            .drawBehind {
                if (shown <= 0f) return@drawBehind
                drawRect(
                    brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                        0f to scrim.copy(alpha = 0f),
                        0.45f to scrim.copy(alpha = 0.88f * shown),
                        1f to scrim.copy(alpha = shown),
                    ),
                )
            },
    )
}

/**
 * Whether the list's top fade needs an offscreen pass: only over a wallpaper (image or gradient),
 * where it must cut the text itself. On the plain page a scrim in the page colour looks the same and
 * costs no extra layer for every frame of a stream.
 */
internal fun topFadeNeedsLayer(wallpaper: WallpaperMode): Boolean = wallpaper != WallpaperMode.None

/**
 * Fades the content out over [height] at the top edge (the list scrolls under the header softly).
 * With a [scrim] (the page colour behind a list with no wallpaper) it is a gradient drawn over the
 * content; without one, the content is masked in an offscreen layer.
 */
private fun Modifier.topEdgeFade(height: androidx.compose.ui.unit.Dp, scrim: Color?): Modifier =
    if (scrim != null) {
        this.drawWithContent {
            drawContent()
            val fade = height.toPx().coerceAtMost(size.height)
            drawRect(
                brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                    0f to scrim,
                    1f to scrim.copy(alpha = 0f),
                    startY = 0f,
                    endY = fade,
                ),
                size = androidx.compose.ui.geometry.Size(size.width, fade),
            )
        }
    } else {
        this
            .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fade = height.toPx().coerceAtMost(size.height)
                drawRect(
                    brush = androidx.compose.ui.graphics.Brush.verticalGradient(
                        0f to androidx.compose.ui.graphics.Color.Transparent,
                        1f to androidx.compose.ui.graphics.Color.Black,
                        startY = 0f,
                        endY = fade,
                    ),
                    size = androidx.compose.ui.geometry.Size(size.width, fade),
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                )
            }
    }

/** Rooms: a long reply folds at about this many lines of text. */
private const val ROOM_FOLD_LINES = 8

/** Rooms: the gap above a message that continues the same agent's turn. */
private val ROOM_CONTINUATION_GAP = 6.dp

/** Rooms: the gap above a hand-off reply, where its connector line runs. */
private val HANDOFF_GAP = 20.dp

/** U8b - the list row that holds a failed reply's card. */
private const val ReplyErrorsKey = "ReplyErrors"

/** Extra room under a pinned question's answer, so a block that shrinks at once cannot drag the question down. */
private val PIN_SLACK = 64.dp

/** The longest the end of a turn waits for the reply's last words before it settles anyway. */
private const val REPLY_REVEAL_WAIT_MS = 10_000L

/** From the last word to the buttons (180 ms) and the stats after them (80 ms): the finish beat. */
private const val REPLY_FINISH_BEAT_MS = 260L

/** After the finish beat the list follows a little longer, so the opened buttons come fully into view. */
private const val REPLY_FOLLOW_TAIL_MS = 400L

/**
 * Whose face, name and model a message shows: in a room, the member that wrote it
 * ([UIMessage.speakerId]). A message with no speaker (any 1:1 chat, and every message written
 * before rooms existed) belongs to the chat's own assistant, so nothing changes outside a room.
 */
internal fun speakerAssistantOf(
    message: UIMessage,
    assistantById: Map<Uuid, me.rerere.rikkahub.data.model.Assistant>,
    chatAssistantId: Uuid,
): me.rerere.rikkahub.data.model.Assistant? = assistantById[message.speakerId ?: chatAssistantId]

/**
 * The member a swipe on [message] replies to: in a room ([roster] not null), the member who wrote
 * an answer that is no longer being written ([streaming]). Null for his own messages and outside
 * a room. Every room offers it, a room saved to take turns too.
 */
internal fun swipeReplyPeer(
    message: UIMessage,
    roster: me.rerere.rikkahub.ui.components.room.RoomRoster?,
    streaming: Set<Uuid>,
): me.rerere.rikkahub.ui.components.room.RoomPeer? {
    if (roster == null || message.role != MessageRole.ASSISTANT || message.id in streaming) return null
    return roster.peer(message.speakerId)
}

package me.rerere.rikkahub.ui.pages.chat

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.AlertDialog
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.richtext.LocalImageEditAction
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import me.rerere.rikkahub.ui.pages.chat.room.RoomBoardCounts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import me.rerere.rikkahub.ui.components.message.replyRevealTailMs
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import me.rerere.rikkahub.utils.stripMarkdown
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChatAdd
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.ui.components.ai.codexUsageCompactText
import me.rerere.rikkahub.ui.components.ai.codexUsagePrimaryText
import me.rerere.rikkahub.ui.components.ai.codexUsageSnapshot
import me.rerere.rikkahub.ui.components.ai.codexWindowShortLabels
import me.rerere.rikkahub.data.ai.metadata.resolveContextLength
import me.rerere.rikkahub.data.datastore.getContextCompactionTargetTokens
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.forConversation
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.isForkTitle
import me.rerere.rikkahub.ui.components.ai.ChatAttachmentPickerActions
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.FilesPicker
import me.rerere.rikkahub.ui.components.ai.SearchMode
import me.rerere.rikkahub.ui.components.ai.researchDepth
import me.rerere.rikkahub.ui.components.ai.ComposerOptions
import me.rerere.rikkahub.ui.components.ai.ComposerPicker
import me.rerere.rikkahub.ui.components.ai.rememberComposerPickerState
import me.rerere.rikkahub.ui.components.ai.completion.ConversationCompletionProvider
import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.PendingVoiceLaunch
import me.rerere.rikkahub.utils.decodeRouteText
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.switchToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.lastRoundSpeakers
import me.rerere.rikkahub.ui.components.ai.completion.RoomMentionCandidate
import me.rerere.rikkahub.ui.components.ai.completion.RoomMentionCompletionProvider
import me.rerere.rikkahub.ui.pages.chat.room.RoomBar
import me.rerere.rikkahub.ui.pages.chat.room.RoomSettingsSheet
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.filterNotNull
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces

@Composable
fun ChatPage(id: Uuid, text: String?, files: List<Uri>, nodeId: Uuid? = null) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString())
        }
    )
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    // Leaving the app saves the draft at once: the typing pause that triggers a save may not come.
    val draftLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(draftLifecycle, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) vm.flushDraft()
        }
        draftLifecycle.lifecycle.addObserver(observer)
        onDispose { draftLifecycle.lifecycle.removeObserver(observer) }
    }

    val storedSetting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    // This chat's own model choice stands in for the assistant's default on this screen.
    val setting = remember(storedSetting, conversation.chatModelId) {
        storedSetting.forConversation(conversation.chatModelId)
    }
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    // A light tick when the visible chat's answer finishes - not on stop or error.
    val finishHaptic = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // Counts the list's "reply settled" beats: the last word is on screen and the buttons are in.
    val replySettled = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(vm) {
        snapshotFlow { loadingJob }.filterNotNull().collect { job ->
            val settledBefore = replySettled.intValue
            launch {
                job.join()
                val reply = vm.conversation.value.currentMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                val waitsForApproval = reply?.parts?.any { it is me.rerere.ai.ui.UIMessagePart.Tool && it.isPending } == true
                // The reply is still revealing its last words; the tick lands with the finish beat
                // (when they and the buttons are on screen), not when the network ends. A list that
                // is not showing never says so: fall back after a short wait.
                if (!waitsForApproval) {
                    kotlinx.coroutines.withTimeoutOrNull(REPLY_SETTLED_WAIT_MS) {
                        snapshotFlow { replySettled.intValue }.first { it != settledBefore }
                    } ?: delay(replyRevealTailMs())
                }
                if (!job.isCancelled && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    when {
                        reply == null -> Unit
                        waitsForApproval -> finishHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        reply.stopReason == null -> finishHaptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        else -> Unit
                    }
                }
            }
        }
    }
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val enableWebSearch by vm.enableWebSearch.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Clear input focus so popup transitions cannot reopen the keyboard.
    // fix 2026-10-15 - the compose-level hide alone raced an IME re-show on device (the
    // composer kept focus and the soft keyboard re-summoned over the open drawer, burying
    // the drawer's bottom row); the window-level controller is authoritative.
    val drawerImeView = androidx.compose.ui.platform.LocalView.current
    val drawerImeContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
            val window = (drawerImeView.context as? android.app.Activity)?.window
            if (window != null) {
                androidx.core.view.WindowInsetsControllerCompat(window, drawerImeView)
                    .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            }
            // fix 2026-10-15 - belt-and-braces: the compose hide raced the re-show, so ask
            // the platform IMM directly too, twice, so the drawer-open animation cannot
            // bring the keyboard back over the drawer's bottom row.
            val imm = drawerImeContext.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            android.util.Log.i("ChatPageDrawer", "drawer opened - hiding IME (imm=${imm != null})")
            // The android-view-level focus drop is the reliable half: with no focused view
            // holding an input connection the IME cannot re-summon itself mid-animation.
            runCatching { drawerImeView.clearFocus() }
            imm?.hideSoftInputFromWindow(drawerImeView.windowToken, 0)
            kotlinx.coroutines.delay(250)
            runCatching { drawerImeView.clearFocus() }
            imm?.hideSoftInputFromWindow(drawerImeView.windowToken, 0)
            kotlinx.coroutines.delay(250)
            imm?.hideSoftInputFromWindow(drawerImeView.windowToken, 0)
        }
    }

    @Suppress("DEPRECATION")  // LocalWindowInfo replaces this in a future Compose bump
    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting)

    // Wire-up round - quick-entry voice (QS tile / voice shortcut / widget). Each request
    // is CLAIMED exactly once: this effect runs on first composition (screen opened by the
    // launch intent) and again on every counter bump (request while this screen is already
    // composed). The old per-screen revision marker was seeded at 0 for
    // every new composition, so one request made every later-opened chat auto-start voice
    // mode; claims are process-global, so a request is delivered to exactly one screen.
    val voiceLaunchRequests by PendingVoiceLaunch.requests.collectAsStateWithLifecycle()
    LaunchedEffect(voiceLaunchRequests) {
        if (PendingVoiceLaunch.claim()) {
            startVoiceMode()
        }
    }

    val inputState = vm.inputState

    // 初始化输入状态（处理传入的 files 和 text 参数）
    LaunchedEffect(files, text) {
        if ((files.isEmpty() && text == null) || !vm.claimRouteArgs()) return@LaunchedEffect
        if (files.isNotEmpty()) {
            // Phase A full-protocol round - the copy + managed-file Room write are disk/IO
            // work; running them on the composition (main) thread froze the UI for large
            // shares and could ANR. Mime lookups may query the content resolver, so they
            // move off-thread too.
            val (localFiles, contentTypes) = withContext(Dispatchers.IO) {
                filesManager.createChatFilesByContents(files) to
                    files.map { file -> filesManager.getFileMimeType(file) }
            }
            val fileNames = withContext(Dispatchers.IO) {
                files.map { file -> runCatching { filesManager.getFileNameFromUri(file) }.getOrNull() }
            }
            val parts = buildList {
                localFiles.forEachIndexed { index, file ->
                    val type = contentTypes.getOrNull(index)
                    if (type?.startsWith("image/") == true) {
                        add(UIMessagePart.Image(url = file.toString()))
                    } else if (type?.startsWith("video/") == true) {
                        add(UIMessagePart.Video(url = file.toString()))
                    } else if (type?.startsWith("audio/") == true) {
                        add(UIMessagePart.Audio(url = file.toString()))
                    } else {
                        // A shared PDF or document attaches as a file the model reads.
                        add(
                            UIMessagePart.Document(
                                url = file.toString(),
                                fileName = fileNames.getOrNull(index) ?: file.lastPathSegment ?: "file",
                                mime = type ?: "application/octet-stream",
                            ),
                        )
                    }
                }
            }
            inputState.messageContent = parts
        }
        decodeRouteText(text)?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.setMessageText(decodedText)
            }
        }
    }

    val chatListState = rememberLazyListState()
    // Where this chat was left, so it reopens there (saved a moment after scrolling stops).
    val readingSpots: me.rerere.rikkahub.data.chat.ReadingSpotStore = koinInject()
    LaunchedEffect(conversation.id) {
        snapshotFlow {
            Triple(
                chatListState.layoutInfo.visibleItemsInfo.firstOrNull()?.key,
                chatListState.firstVisibleItemScrollOffset,
                !chatListState.canScrollForward,
            )
        }.collectLatest { (key, offset, atBottom) ->
            delay(600)
            val nodeId = key as? Uuid ?: return@collectLatest
            if (!vm.chatListInitialized) return@collectLatest
            readingSpots.save(
                conversation.id.toString(),
                me.rerere.rikkahub.data.chat.ReadingSpot(nodeId.toString(), offset, atBottom, System.currentTimeMillis()),
            )
        }
    }
    // The sidebar's unread dot: while this chat is on screen its replies count as read. Rooms (C4):
    // each time it comes on screen is a new visit for "Since you left" (see ChatVM.setOnScreen).
    androidx.lifecycle.compose.LifecycleResumeEffect(conversation.id) {
        vm.setOnScreen(true)
        onPauseOrDispose { vm.setOnScreen(false) }
    }
    // A reply ran while the app was away and the floating bubble lacked its permission: ask once.
    val bubbleController: me.rerere.rikkahub.service.bubble.ReplyBubbleController = koinInject()
    val bubbleWanted by bubbleController.permissionWanted.collectAsStateWithLifecycle()
    val bubbleContext = LocalContext.current
    fun bubbleAsked() {
        bubbleController.permissionAsked()
        vm.updateSettings { it.copy(displaySetting = it.displaySetting.copy(replyBubbleAsked = true)) }
    }
    me.rerere.rikkahub.ui.components.ui.AppConfirmDialog(
        show = bubbleWanted && storedSetting.displaySetting.replyBubble && !storedSetting.displaySetting.replyBubbleAsked,
        title = stringResource(R.string.reply_bubble_offer_title),
        confirmText = stringResource(R.string.reply_bubble_offer_turn_on),
        dismissText = stringResource(R.string.reply_bubble_offer_not_now),
        onConfirm = {
            me.rerere.rikkahub.service.bubble.requestOverlayPermission(bubbleContext)
            bubbleAsked()
        },
        onDismiss = { bubbleAsked() },
    ) {
        Text(stringResource(R.string.reply_bubble_offer_text))
    }
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                // Map the node through the compaction grouping the list uses;
                // the raw node index landed past its group in compacted conversations.
                val groupIndex = conversation.messageNodes.compactionGroupIndexOf(nodeId)
                if (groupIndex >= 0) {
                    chatListState.scrollToItem(groupIndex)
                }
            } else {
                // U6 - replies came while it was away: it opens on the first of them, under its
                // "N new" line. The read marks arrive as the chat opens; wait for them briefly.
                if (!vm.unreadKnown) {
                    kotlinx.coroutines.withTimeoutOrNull(UNREAD_MARKS_WAIT_MS) { snapshotFlow { vm.unreadKnown }.first { it } }
                }
                val unreadRow = unreadMark(conversation.messageNodes, vm.unreadSinceMs)
                    ?.let { conversation.messageNodes.compactionGroupIndexOf(it.nodeId) }
                    ?.takeIf { it >= 0 }
                // Reopens where it was left; read to the end (or never opened) means the bottom.
                val spot = unreadRow?.let { it to 0 } ?: me.rerere.rikkahub.data.chat.readingSpotTarget(
                    readingSpots.get(conversation.id.toString()),
                ) { conversation.messageNodes.compactionGroupIndexOf(it) }
                if (spot != null) {
                    chatListState.scrollToItem(spot.first, spot.second)
                } else {
                    chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                }
            }
            vm.chatListInitialized = true
        }
    }

    CompositionLocalProvider(LocalSettings provides setting) {
    when {
        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        currentId = conversation.id,
                        vm = vm,
                        settings = setting,
                        permanent = true,
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    onReplySettled = { replySettled.intValue++ },
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = true,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                )
            }
        }

        else -> {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        currentId = conversation.id,
                        vm = vm,
                        settings = setting,
                        // fix 2026-10-15 - move focus into the drawer on open so the chat
                        // composer releases the IME (the compose-level hide alone raced the
                        // soft keyboard re-show over the open drawer).
                        focusOnOpen = drawerState.isOpen,
                        onCloseDrawer = { scope.launch { drawerState.close() } },
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    onReplySettled = { replySettled.intValue++ },
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = false,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                )
            }
            // The duplicate BackHandler that lived here (same
            // predicate, same action as the one above) is gone: it silently shadowed it.
        }
    }
    }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: () -> Unit,
    onReplySettled: () -> Unit,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    // Whether the list follows a streaming reply; searching or the outline pauses it.
    val chatFollow = remember(conversation.id) { FollowState() }
    val researchDepth by vm.researchDepth.collectAsStateWithLifecycle()
    // U1 - the "waiting on you" lane: other chats whose reply waits on the owner.
    val waiting by vm.waitingOnOwner.collectAsStateWithLifecycle()
    val waitingElsewhere = remember(waiting, conversation.id) { waiting.filter { it.conversationId != conversation.id } }
    var showWaiting by remember { mutableStateOf(false) }
    if (showWaiting) {
        me.rerere.rikkahub.ui.components.waiting.WaitingSheet(
            items = waitingElsewhere,
            onDismiss = { showWaiting = false },
            onOpen = { id ->
                showWaiting = false
                navigateToChatPage(navController, id)
            },
        )
    }
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val forkFailedLabel = stringResource(R.string.chat_fork_failed)
    val scheduleItRequest = stringResource(R.string.chat_schedule_it_request)
    // A sub-agent's own chat is a read-only log of its work: a bar replaces the composer, and
    // nothing here can send into it (that would race the engine and run under its auto-approve).
    val subAgentLog = me.rerere.rikkahub.ui.components.subagent.rememberSubAgentLog(conversation.id, conversation.title)
    val subAgentLogReadOnly = stringResource(R.string.subagent_log_read_only)
    fun logRefuses(): Boolean {
        if (subAgentLog == null) return false
        toaster.show(subAgentLogReadOnly)
        return true
    }
    val workspaceRepository: WorkspaceRepository = koinInject()
    val conversationDao: me.rerere.rikkahub.data.db.dao.ConversationDAO = koinInject()
    var previewMode by rememberSaveable { mutableStateOf(false) }
    // "Search this chat": a bar under the header; matches are highlighted in the messages, with
    // "3 of 12" and arrows. The outline list (previewMode) opens from that bar.
    var findOpen by rememberSaveable { mutableStateOf(false) }
    var findQuery by rememberSaveable { mutableStateOf("") }
    var findHitsList by remember { mutableStateOf(emptyList<FindHit>()) }
    var findHitsQuery by remember { mutableStateOf("") }
    var findIndex by remember { mutableStateOf(0) }
    // Bumped when the shown match should be scrolled to (a new search or an arrow).
    var findJump by remember { mutableStateOf(0) }
    fun closeFind() {
        previewMode = false
        findOpen = false
        findQuery = ""
        findHitsQuery = ""
        findHitsList = emptyList()
    }
    // Back closes the in-chat search first instead of leaving the chat.
    BackHandler(enabled = previewMode || findOpen) { closeFind() }
    // Read through a snapshot so a streamed chunk does not restart the search (see findHitsFlow).
    val findNodes by rememberUpdatedState(conversation.messageNodes)
    LaunchedEffect(findOpen, findQuery) {
        if (!findOpen || findQuery.isBlank()) {
            findHitsList = emptyList()
            findHitsQuery = ""
            return@LaunchedEffect
        }
        findHitsFlow(snapshotFlow { findNodes }, findQuery)
            .flowOn(Dispatchers.Default)
            .collect { hits ->
                findHitsList = hits
                if (findHitsQuery != findQuery) {
                    // A new search starts at the newest match, nearest where the chat is read.
                    findHitsQuery = findQuery
                    findIndex = (hits.size - 1).coerceAtLeast(0)
                    findJump++
                } else {
                    findIndex = findIndex.coerceIn(0, (hits.size - 1).coerceAtLeast(0))
                }
            }
    }
    val hazeState = rememberHazeState()
    val assistant = setting.getCurrentAssistant()
    var showFilesSheet by remember { mutableStateOf(false) }
    // The composer's model, search and thinking pickers: opened from the "+" sheet, the
    // composer's state chips and the header's "assistant · model" line.
    val composerPickers = rememberComposerPickerState()

    // SOTA round - image edit flow: long-press an image anywhere in the chat → prompt dialog →
    // the image + instruction are sent as a normal chat message (edit_image runs there).
    var imageEditTarget by remember { mutableStateOf<String?>(null) }
    var imageEditPrompt by remember { mutableStateOf("") }
    val imageEditHandler: (String) -> Unit = { url ->
        imageEditTarget = url
        imageEditPrompt = ""
    }
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        onAttachmentAdded = { showFilesSheet = false },
    )
    val allowAudioVideoAttachments = me.rerere.rikkahub.ui.components.ai.acceptsAudioVideo(
        setting.getCurrentChatModel()?.findProvider(setting.providers),
    )

    // audit/rooms P4 - room surface state. Membership is derived, never stored twice: the roster
    // is (host + participants), and the host falls back to the conversation's own assistant -
    // which is exactly how a plain 1:1 chat appears in the sheet before it becomes a room.
    val roomHostId = conversation.roomHostId ?: conversation.assistantId
    val roomMemberIds = remember(roomHostId, conversation.participants) {
        RoomScheduler.members(roomHostId, conversation.participants)
    }
    val roomMembers = remember(roomMemberIds, setting.assistants) {
        val byId = setting.assistants.associateBy { it.id }
        roomMemberIds.mapNotNull { byId[it] }
    }
    // Rooms: each member's name and colour for the transcript and the composer.
    val roomDark = me.rerere.rikkahub.ui.theme.LocalDarkMode.current
    val defaultMemberName = stringResource(R.string.assistant_page_default_assistant)
    val roomRoster = remember(conversation.roomMode, roomHostId, roomMemberIds, setting.assistants, roomDark, defaultMemberName) {
        if (conversation.roomMode.isRoom && roomMemberIds.size > 1) {
            me.rerere.rikkahub.ui.components.room.RoomRoster.of(roomHostId, roomMemberIds, setting.assistants, roomDark, defaultMemberName)
        } else {
            null
        }
    }
    val roomPresence by vm.roomPresence.collectAsStateWithLifecycle()
    // Rooms: the working member the owner is writing a note to.
    var roomNudgeFor by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    // Rooms (C3): the reply being taken aside, while its member choice is open.
    var roomAsideFor by remember(conversation.id) { mutableStateOf<me.rerere.ai.ui.UIMessage?>(null) }
    // Rooms: what a message's controls can do (ask another member, nudge, split decisions).
    val goWithText = stringResource(R.string.room_split_go_with_text)
    val settleText = stringResource(R.string.room_split_settle_text)
    val hearOutText = stringResource(R.string.room_hear_out)
    // Rooms (C3): asides reported by lines here that were deleted since: their line has no "open".
    // Outside a room there are none, and keying on the nodes would compare the whole chat each tick.
    val asideLineIds = if (conversation.roomMode.isRoom) {
        remember(conversation.messageNodes) { me.rerere.rikkahub.room.RoomAside.asidesIn(conversation.currentMessages) }
    } else {
        emptySet()
    }
    val goneAsides by androidx.compose.runtime.produceState(emptySet<Uuid>(), asideLineIds) {
        value = if (asideLineIds.isEmpty()) {
            emptySet()
        } else {
            runCatching {
                val kept = conversationDao.getTitlesByIds(asideLineIds.map { it.toString() }).mapTo(HashSet()) { it.id }
                asideLineIds.filterTo(HashSet()) { it.toString() !in kept }
            }.onFailure { android.util.Log.w("ChatPage", "asides unreadable", it) }.getOrDefault(emptySet())
        }
    }
    // No aside of an aside.
    val canTakeAside = me.rerere.rikkahub.room.RoomAside.canTakeAside(conversation.roomConfig)
    val roomActions = remember(roomRoster, vm, hearOutText, canTakeAside, goneAsides) {
        if (roomRoster == null) {
            null
        } else {
            me.rerere.rikkahub.ui.components.room.RoomActions(
                askAs = { message, member -> vm.askRoomMemberInstead(message, member) },
                nudge = { member -> roomNudgeFor = member },
                decide = { message, member, gist ->
                    vm.markRoomSplit(message.id, member.toString())
                    vm.handleMessageSend(listOf(UIMessagePart.Text(goWithText.replace("%1\$s", gist))), replyTo = member)
                },
                settle = { message, members ->
                    vm.markRoomSplit(message.id, "settle")
                    val names = members.mapNotNull { roomRoster.peer(it)?.name }.joinToString(" ") { "@$it" }
                    vm.handleMessageSend(listOf(UIMessagePart.Text("$names " + settleText)))
                },
                sumUp = { vm.sumUpRoom() },
                // A plain message from him ("Hear Vera out"), tagged so Vera makes her case first.
                hearOut = { member ->
                    roomRoster.peer(member)?.let { peer ->
                        vm.handleMessageSend(listOf(UIMessagePart.Text(hearOutText.replace("%1\$s", peer.name))), replyTo = member, hearOut = true)
                    }
                },
                explainChange = { messageId -> vm.explainRoomMindChange(messageId) },
                takeAside = if (canTakeAside) ({ message -> roomAsideFor = message }) else null,
                // Checked at the tap too: never open an aside that is gone.
                openAside = { aside ->
                    scope.launch {
                        val there = runCatching { conversationDao.getTitlesByIds(listOf(aside.toString())).isNotEmpty() }
                            .getOrDefault(false)
                        if (there) navigateToChatPage(navController, aside)
                    }
                },
                goneAsides = goneAsides,
            )
        }
    }
    roomAsideFor?.let { reply ->
        val roster = roomRoster
        if (roster == null) {
            roomAsideFor = null
        } else {
            val asideFailed = stringResource(R.string.room_aside_failed)
            me.rerere.rikkahub.ui.components.room.RoomAsidePicker(
                roster = roster,
                speaker = reply.speakerId ?: roster.hostId,
                onStart = { members ->
                    roomAsideFor = null
                    val together = me.rerere.rikkahub.room.RoomAside.names(
                        members.mapNotNull { roster.peer(it)?.name },
                        resources.getString(R.string.room_list_separator),
                    )
                    val title = resources.getString(R.string.room_aside_title, together)
                    scope.launch {
                        val aside = vm.takeRoomAside(reply, members, title)
                        if (aside != null) navigateToChatPage(navController, aside) else toaster.show(asideFailed, type = ToastType.Error)
                    }
                },
                onDismiss = { roomAsideFor = null },
            )
        }
    }
    roomNudgeFor?.let { member ->
        val peer = roomRoster?.peer(member)
        if (peer == null) {
            roomNudgeFor = null
        } else {
            val sentText = stringResource(R.string.room_nudge_sent, peer.name)
            val lateText = stringResource(R.string.room_nudge_late, peer.name)
            me.rerere.rikkahub.ui.components.room.NudgeDialog(
                peer = peer,
                onSend = { text ->
                    val taken = vm.nudgeRoomMember(member, text)
                    roomNudgeFor = null
                    toaster.show(if (taken) sentText else lateText)
                },
                onDismiss = { roomNudgeFor = null },
            )
        }
    }
    if (roomRoster != null) me.rerere.rikkahub.ui.components.room.RoomHaptics(roomPresence)
    var roomModelFor by remember { mutableStateOf<Uuid?>(null) }
    // Rooms: the power armed from the chips above the composer (a whisper names its member).
    // Spent by the next send; leaving the room drops it.
    val roomArm = remember(conversation.id) { me.rerere.rikkahub.ui.components.room.RoomComposerArm() }
    // Rooms: the agent message the next send answers (swipe right on it).
    var roomReplyTo by remember(conversation.id) {
        mutableStateOf<me.rerere.rikkahub.ui.components.room.RoomReplyTarget?>(null)
    }
    // Rooms: "Run as team task" arms Team task with the goal in the composer (it never sends).
    val roomComposerArm: ((me.rerere.rikkahub.room.RoomComposerMode, String) -> Unit)? = if (roomRoster != null) {
        { mode, text ->
            inputState.editingMessage = null
            inputState.setMessageText(text)
            roomReplyTo = null
            roomArm.arm(mode)
        }
    } else {
        null
    }
    // Rooms: the "+" sheet's Model and Thinking apply to everyone in the room. Read from the
    // stored settings, as the engine reads each member's model.
    val roomStoredSettings by vm.settings.collectAsStateWithLifecycle()
    val roomPicks = remember(roomRoster, conversation.roomConfig, roomMembers, roomStoredSettings) {
        if (roomRoster == null) {
            null
        } else {
            me.rerere.rikkahub.room.RoomModels.summary(conversation.roomConfig, roomMembers.map { it.id }, roomStoredSettings)
        }
    }
    // The room model picker is open for everyone (else for [roomModelFor] alone).
    var roomModelForAll by remember { mutableStateOf(false) }
    var showRoomReasoning by remember { mutableStateOf(false) }
    val roomModelPicker = me.rerere.rikkahub.ui.components.ai.rememberModelListState(
        modelId = if (roomModelForAll) (roomPicks?.model as? me.rerere.rikkahub.room.RoomModels.Pick.One)?.model?.id else null,
        providers = setting.providers,
        type = me.rerere.ai.provider.ModelType.CHAT,
    )
    val openRoomModelForAll = {
        roomModelFor = null
        roomModelForAll = true
        roomModelPicker.open()
    }
    // One stable function for the whole chat: it reads the latest messages when called, so a
    // streaming update does not change the value and redraw the list under it.
    val latestNodes by androidx.compose.runtime.rememberUpdatedState(conversation.messageNodes)
    // The same for the composer's send, steer and long-send: they read the conversation when
    // tapped, so a streamed tick does not make new lambdas and redraw the composer as he types.
    val latestConversation by rememberUpdatedState(conversation)
    val openRoomSheet = remember(vm) { vm::openRoomSheet }
    val roomMessageLookup: (Uuid) -> me.rerere.ai.ui.UIMessage? = remember {
        { id -> latestNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } } }
    }
    val roomCandidates = remember(roomMemberIds, setting.assistants) {
        setting.assistants.filterNot { candidate -> roomMemberIds.contains(candidate.id) }
    }
    // Who spoke in the last round, read from the transcript (no VM plumbing to go stale). Rooms only.
    val roomSpeakers = if (conversation.roomMode.isRoom) {
        remember(conversation.messageNodes) { conversation.currentMessages.lastRoundSpeakers().map { it.toString() } }
    } else {
        emptyList()
    }
    // Rooms (C3): an aside of a room. Its title says who is in it and where it came from; Done
    // (and Back, once a member has replied) brings one line back to the room and returns there.
    val asideOf = conversation.roomConfig.asideOf
    // Whether the room lookup has finished: a null room then means it was deleted, not unread yet.
    var asideRoomChecked by remember(asideOf) { mutableStateOf(false) }
    val asideRoom by androidx.compose.runtime.produceState<me.rerere.rikkahub.data.db.dao.ConversationTitleRow?>(null, asideOf) {
        value = asideOf?.let { room ->
            runCatching { conversationDao.getTitlesByIds(listOf(room.toString())).firstOrNull() }
                .onFailure { android.util.Log.w("ChatPage", "aside: room unreadable", it) }
                .getOrNull()
        }
        asideRoomChecked = true
    }
    val asideReplied = remember(asideOf, conversation.messageNodes) {
        asideOf != null && me.rerere.rikkahub.room.RoomAside.memberReplies(conversation.currentMessages).isNotEmpty()
    }
    // Once per close: a second Done, or Done then Back, while leaving does nothing.
    var asideLeaving by remember(conversation.id) { mutableStateOf(false) }
    val closeAside: () -> Unit = {
        val room = conversation.roomConfig.asideOf
        when {
            room == null || asideLeaving -> Unit
            asideRoom != null -> {
                asideLeaving = true
                if (asideReplied) vm.closeRoomAside()
                // Back to the room when it is right below, else the room takes the aside's place
                // (an aside opened on its own would otherwise leave Back nowhere to go).
                val roomKey = room.toString()
                navController.leaveTo(me.rerere.rikkahub.Screen.Chat(id = roomKey)) { (it as? me.rerere.rikkahub.Screen.Chat)?.id == roomKey }
            }
            // A room deleted since has nothing to go back to. Not latched: nothing was left.
            asideRoomChecked -> navController.popBackStack()
            // Still looking the room up: nothing happens, and the next tap goes.
            else -> Unit
        }
    }
    // Only while the room is there to go back to: an aside whose room was deleted (or not read
    // yet) leaves Back to the system, so it can never trap him.
    BackHandler(enabled = asideRoom != null && asideReplied && !asideLeaving && !previewMode && !findOpen && !drawerState.isOpen) { closeAside() }
    val roomSheetVisible by vm.roomSheetVisible.collectAsStateWithLifecycle()
    // The board, read straight from the store instead of through the VM:
    // it is an observed query, and a VM field would be a second copy that can go stale between
    // rounds. Null when the store is not available (preview, or a build without the binding).
    val roomTaskStore = remember {
        runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.room.RoomTaskStore>()
        }.getOrNull()
    }
    // One subscription per chat: the flow built inline was a new query on every streamed chunk.
    val roomBoardFlow = remember(roomTaskStore, conversation.id) { roomTaskStore?.board(conversation.id.toString()) }
    val roomBoardTasks = roomBoardFlow
        ?.collectAsStateWithLifecycle(initialValue = emptyList())
        ?.value
        .orEmpty()
    val roomClaimStore = remember {
        runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.room.RoomClaimStore>()
        }.onFailure { android.util.Log.w("ChatPage", "room claims unavailable", it) }.getOrNull()
    }
    val roomClaimsFlow = remember(roomClaimStore, conversation.id) { roomClaimStore?.claims(conversation.id.toString()) }
    val roomClaims = roomClaimsFlow
        ?.collectAsStateWithLifecycle(initialValue = emptyList())
        ?.value
        .orEmpty()
    val roomBoardCounts = remember(roomBoardTasks) {
        RoomBoardCounts.of(roomBoardTasks)
    }
    // N3 - a chat room (his pick, else read from the room) hides the work machinery.
    val roomSocial = remember(conversation.roomConfig) {
        conversation.roomConfig.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
    }

    val completionProviders = remember(
        assistant.workspaceId,
        conversation.workspaceCwd,
        workspaceRepository,
        conversationDao,
        assistant.id,
        roomMembers,
        conversation.roomMode,
        assistant.subAgents,
    ) {
        buildList {
            assistant.workspaceId?.let { workspaceId ->
                add(
                    WorkspaceCompletionProvider(
                        workspaceId = workspaceId.toString(),
                        repository = workspaceRepository,
                        currentCwd = conversation.workspaceCwd,
                    )
                )
            }
            // SOTA plan 4.2 - "@" over conversations (pointer marker the agent can resolve).
            add(ConversationCompletionProvider(conversationDao, assistant.id.toString()))
            // Batch 4 Team - "@" over this assistant's teammates (1:1 chats only).
            me.rerere.rikkahub.ui.components.ai.completion.subAgentMentionProvider(assistant, conversation.roomMode.isRoom)?.let(::add)
            // audit/rooms P4 - "@" over the room's members. Members outscore the conversation
            // palette, so in a room naming a participant is the first suggestion.
            if (conversation.roomMode.isRoom && roomMembers.isNotEmpty()) {
                add(
                    RoomMentionCompletionProvider(
                        roomMembers.map { RoomMentionCandidate(it.id, it.name) }
                    )
                )
            }
        }
    }

    // SOTA plan 4.3 - regenerate diff: session-scoped bar + compare dialog.
    // Delete confirms with a long-press cue.
    val deleteHaptic = LocalHapticFeedback.current
    val regenDiffState by vm.regenDiff.collectAsStateWithLifecycle()
    val deleteUndoState by vm.deleteUndo.collectAsStateWithLifecycle()
    // A restored draft says so (it used to appear silently).
    val draftRestored by vm.draftRestored.collectAsStateWithLifecycle()
    val draftRestoredLabel = stringResource(R.string.chat_page_draft_restored)
    LaunchedEffect(draftRestored) {
        if (draftRestored) {
            toaster.show(draftRestoredLabel)
            vm.consumeDraftRestored()
        }
    }
    val panelState by vm.panelState.collectAsStateWithLifecycle()
    var showRegenDiffSheet by rememberSaveable { mutableStateOf(false) }
    // Message delete gets an explicit confirm step (one-tap permanent delete
    // was the only destructive action in chat without one).
    if (showRegenDiffSheet) {
        regenDiffState?.newText?.let { newText ->
            val previousText = regenDiffState!!.previousText
            // The diff of two long replies is costly; recompute it only when either text changes.
            val chunks = remember(previousText, newText) { wordDiff(previousText, newText) }
            RegenDiffDialog(
                chunks = chunks,
                onDismiss = { showRegenDiffSheet = false },
            )
        }
    }

    // SOTA plan 6.1 - the panel sheet (answers from up to three models).
    val panelChoices by vm.panelChoices.collectAsStateWithLifecycle()
    panelChoices?.let { choices ->
        PanelConfirmSheet(
            choices = choices,
            onAsk = { vm.askPanel(choices.prompt, it) },
            onDismiss = { vm.dismissPanelChoices() },
        )
    }
    panelState?.let { panel ->
        PanelSheet(state = panel, onFollowUp = { vm.panelFollowUp(it) }, onDismiss = { vm.dismissPanel() })
    }

    // SOTA plan 6.1 - ask the panel: the current DRAFT when one is typed (ask once, compare,
    // then send), else the last user message. With neither, say so instead of doing nothing.
    val askPanel: () -> Unit = {
        val draft = inputState.textContent.text.toString().trim()
        val prompt = if (draft.isNotEmpty()) {
            draft
        } else {
            conversation.messageNodes.asReversed()
                .map { it.currentMessage }
                .firstOrNull(me.rerere.rikkahub.room.RoomAside::opensRound)
                ?.toText()
        }
        if (prompt.isNullOrBlank()) {
            toaster.show(context.getString(R.string.chat_panel_needs_prompt))
        } else {
            vm.preparePanel(prompt)
        }
    }

    // The title sheet: what belongs to this chat, and the actions that left the header.
    var showChatOptions by remember { mutableStateOf(false) }
    // 2.8.54 - per-chat wallpaper dialog state (entry lives in the chat options sheet).
    var showWallpaperDialog by remember { mutableStateOf(false) }
    var showChatExport by remember { mutableStateOf(false) }
    var confirmDeleteChat by remember { mutableStateOf(false) }
    // The delete and its Undo run in the activity-scoped drawer view model: this screen leaves.
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = LocalActivity.current as ComponentActivity)
    // A chat just deleted: deleting the open chat brings up this new page with the drawer closed,
    // so its Undo shows here too (the drawer shows its own while open).
    val undoDeletedChat by drawerVm.undoDeleted.collectAsStateWithLifecycle()
    val deleteFailed = stringResource(R.string.setting_files_page_delete_failed_toast)
    if (showChatOptions) {
        ChatTitleSheet(
            conversation = conversation,
            settings = setting,
            vm = vm,
            onDismiss = { showChatOptions = false },
            onSearch = { findOpen = true },
            onAskPanel = askPanel,
            onOpenWallpaper = { showWallpaperDialog = true },
            onExport = { showChatExport = true },
            onDelete = { confirmDeleteChat = true },
        )
    }
    if (showWallpaperDialog) {
        WallpaperDialog(
            wallpaper = conversation.wallpaper,
            onUpdate = { vm.setWallpaper(it) },
            onDismiss = { showWallpaperDialog = false },
        )
    }
    if (showChatExport) {
        ChatExportSheet(
            visible = true,
            onDismissRequest = { showChatExport = false },
            conversation = conversation,
            selectedMessages = conversation.messageNodes.visibleInChat().map { it.currentMessage },
        )
    }
    me.rerere.rikkahub.ui.components.ui.AppConfirmDialog(
        show = confirmDeleteChat,
        title = stringResource(R.string.chat_page_delete),
        confirmText = stringResource(R.string.chat_page_delete),
        dismissText = stringResource(R.string.cancel),
        destructive = true,
        onConfirm = {
            confirmDeleteChat = false
            scope.launch {
                if (drawerVm.deleteChat(conversation)) {
                    navController.dropDeletedChat(conversation.id.toString(), me.rerere.rikkahub.Screen.Chat(Uuid.random().toString()))
                } else toaster.show(deleteFailed, type = ToastType.Error)
            }
        },
        onDismiss = { confirmDeleteChat = false },
    ) {
        Text(
            stringResource(
                chatDeleteConfirmRes(conversation.isEphemeral),
                conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) },
            ),
        )
    }

    // audit/rooms P4 - the room sheet. Opened from the top bar (rooms) or the drawer row (any
    // chat: adding a second assistant is how a 1:1 becomes a room).
    if (roomSheetVisible) {
        RoomSettingsSheet(
            mode = conversation.roomMode,
            members = roomMembers,
            hostId = roomHostId,
            available = roomCandidates,
            onModeChange = vm::setRoomMode,
            onAdd = vm::addRoomMember,
            onRemove = vm::removeRoomMember,
            onHostChange = vm::setRoomHost,
            boardTasks = roomBoardTasks,
            boardMemberNames = remember(roomMembers, roomCandidates, defaultMemberName) {
                (roomMembers + roomCandidates).associate {
                    it.id.toString() to me.rerere.rikkahub.room.RoomText.memberName(it.name, defaultMemberName)
                }
            },
            onDropTask = { taskId ->
                roomTaskStore?.let { store ->
                    // Fire-and-forget: the board is an observed query, so the row disappears on its
                    // own when the write lands. No local state to keep in sync.
                    vm.viewModelScope.launch { store.drop(taskId) }
                }
            },
            boardClaims = roomClaims,
            onWithdrawClaim = { claimId ->
                roomClaimStore?.let { store ->
                    vm.viewModelScope.launch { store.withdraw(conversation.id.toString(), claimId, member = null) }
                }
            },
            onEndRoom = {
                vm.setRoomMode(RoomMode.NONE)
                vm.dismissRoomSheet()
            },
            onDismiss = vm::dismissRoomSheet,
            config = conversation.roomConfig,
            onConfigChange = vm::updateRoomConfig,
            roster = roomRoster,
            modelNameOf = { id -> id?.let { setting.findModelById(it) }?.let { prettyModelName(it.displayName, it.modelId) } },
            onPickModel = { member ->
                roomModelFor = member
                roomModelForAll = false
                roomModelPicker.open()
            },
            onColour = vm::setAgentAccent,
            spentToday = me.rerere.rikkahub.ui.components.message.formatCost(
                conversation.roomConfig.spentToday(java.time.LocalDate.now().toString()).usd
            ),
        )
    }
    // Rooms: a model for one member, or for everyone, in this room only.
    me.rerere.rikkahub.ui.components.ai.ModelListSheet(
        state = roomModelPicker,
        onSelect = { model ->
            if (roomModelForAll) {
                vm.setRoomModelForEveryone(model.id)
            } else {
                roomModelFor?.let { member ->
                    vm.updateRoomConfig { it.copy(models = it.models + (member.toString() to model.id.toString())) }
                }
            }
            roomModelPicker.close()
        },
    )
    // Rooms: the "+" sheet's Thinking, for everyone in the room.
    if (showRoomReasoning) {
        me.rerere.rikkahub.ui.components.ai.ReasoningPicker(
            reasoningLevel = conversation.roomConfig.reasoningLevel ?: me.rerere.ai.core.ReasoningLevel.AUTO,
            onDismissRequest = { showRoomReasoning = false },
            onUpdateReasoningLevel = { level -> vm.setRoomReasoning(level) },
            onEachOwn = {
                vm.setRoomReasoning(null)
                showRoomReasoning = false
            },
        )
    }


    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        AssistantBackground(
            setting = setting,
            conversationWallpaper = conversation.wallpaper,
            modifier = Modifier.hazeSource(hazeState),
        )
        Scaffold(
            topBar = {
                Column {
                // Rooms: the room itself is the title (its faces, its name, what it is doing), in
                // place of "New chat · host" and of a second strip under the bar.
                val roomTitle: (@Composable () -> Unit)? = roomRoster?.let { roster ->
                    {
                        // On screen: the app in front, and no drawer over the faces.
                        val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
                        me.rerere.rikkahub.ui.components.room.RoomTopBarTitle(
                            chatTitle = conversation.title,
                            purpose = conversation.roomConfig.purpose,
                            roster = roster,
                            presence = roomPresence,
                            visible = lifecycleState.isAtLeast(Lifecycle.State.RESUMED) && (bigScreen || !drawerState.isOpen),
                            onOpenRoom = { vm.openRoomSheet() },
                            onOpenOptions = { showChatOptions = true },
                            onLetSpeak = { member ->
                                if (!vm.letRaisedHandSpeak(member)) toaster.show(context.getString(R.string.room_busy_try_after_round))
                            },
                            onNudge = { member -> roomNudgeFor = member },
                            isEphemeral = conversation.isEphemeral,
                            isFork = isForkTitle(conversation.title),
                            social = roomSocial,
                        )
                    }
                }
                // Rooms (C3): an aside reads "Aside · Rex, Vera", from the room it came from.
                val asideTitle: (@Composable () -> Unit)? = if (asideOf != null) {
                    {
                        me.rerere.rikkahub.ui.components.room.RoomAsideTitle(
                            together = me.rerere.rikkahub.room.RoomAside.names(
                                roomMembers.map { me.rerere.rikkahub.room.RoomText.memberName(it.name, defaultMemberName) },
                                stringResource(R.string.room_list_separator),
                            ),
                            from = asideRoom?.title,
                            onClick = { showChatOptions = true },
                        )
                    }
                } else {
                    null
                }
                TopBar(
                    roomTitle = asideTitle ?: roomTitle,
                    onAsideDone = if (asideOf != null) closeAside else null,
                    waitingElsewhere = waitingElsewhere.size,
                    onOpenWaiting = { showWaiting = true },
                    onUpdateSettings = { vm.updateSettings(it) },
                    onOpenChatOptions = { showChatOptions = true },
                    // A sub-agent's log is read-only: no model to pick.
                    onOpenModelPicker = if (subAgentLog == null) {
                        { composerPickers.show(ComposerPicker.Model) }
                    } else {
                        null
                    },
                    settings = setting,
                    conversation = conversation,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
                    onNewChat = {
                        switchToChatPage(navController)
                    },
                    onQuickCompress = {
                        val window = setting.getCurrentChatModel()?.let { setting.resolveContextLength(it) }
                        vm.handleCompressContext(
                            additionalPrompt = "",
                            targetTokens = setting.getContextCompactionTargetTokens(window),
                            keepRecentMessages = 32,
                        )
                    },
                )
                androidx.compose.animation.AnimatedVisibility(findOpen) {
                    ChatFindBar(
                        query = findQuery,
                        onQueryChange = { findQuery = it },
                        current = findIndex,
                        count = findHitsList.size,
                        outline = previewMode,
                        onPrevious = {
                            findIndex = stepFind(findIndex, findHitsList.size, forward = false)
                            findJump++
                        },
                        onNext = {
                            findIndex = stepFind(findIndex, findHitsList.size, forward = true)
                            findJump++
                        },
                        onToggleOutline = { previewMode = !previewMode },
                        onClose = { closeFind() },
                    )
                }
                // audit/rooms P4 - a room with no roster yet (one member) keeps the old strip under
                // the bar, in the same topBar slot so Scaffold measures it. An aside of one is not
                // a room waiting for members: its title already says who is in it.
                if (conversation.roomMode.isRoom && roomRoster == null && asideOf == null) {
                    RoomBar(
                        mode = conversation.roomMode,
                        members = roomMembers,
                        lastRoundSpeakers = roomSpeakers,
                        board = roomBoardCounts,
                        onClick = { vm.openRoomSheet() },
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(bottom = 6.dp),
                    )
                }
                }
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
                val composerBackdrop = MaterialTheme.colorScheme.background
                Column(
                    // The transcript scrolls under the bottom bar. Without a backdrop the
                    // strip around the composer and under the navigation bar showed the
                    // message text behind it. A short fade above the bar, then the page
                    // colour down to the screen edge. The blur effect draws its own.
                    modifier = if (setting.displaySetting.enableBlurEffect) {
                        Modifier
                    } else {
                        Modifier.drawBehind {
                            val fade = 28.dp.toPx()
                            drawRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, composerBackdrop),
                                    startY = -fade,
                                    endY = 0f,
                                ),
                                topLeft = Offset(0f, -fade),
                                size = Size(size.width, fade),
                            )
                            drawRect(color = composerBackdrop, size = size)
                        }
                    },
                ) {
                    regenDiffState?.newText?.let {
                        RegenDiffBar(
                            onView = { showRegenDiffSheet = true },
                            onDismiss = { vm.dismissRegenDiff() },
                        )
                    }
                    // The deletion undo window.
                    deleteUndoState?.let {
                        DeleteUndoBar(
                            onUndo = { vm.undoDelete() },
                            onDismiss = { vm.dismissDeleteUndo() },
                        )
                    }
                    // Undo for a chat just deleted, which comes back in this page's place.
                    undoDeletedChat?.takeIf { !bigScreen && !drawerState.isOpen }?.let { deleted ->
                        DeleteUndoBar(
                            message = chatDeletedRes(deleted.isEphemeral),
                            onUndo = { drawerVm.undoDelete { back -> switchToChatPage(navController, back) } },
                            onDismiss = {},
                        )
                    }
                    me.rerere.rikkahub.ui.components.ai.LongTaskBar(conversation)
                    TermuxStatusBars(conversation.id)
                    OutsideTextBar(conversation.currentMessages, idle = loadingJob == null, onTrust = { vm.trustOutsideText() })
                // Rooms: today's budget, and who the draft goes to, above the composer.
                // Rooms: the team task, its plan and where it is.
                val teamTask = conversation.roomConfig.teamTask?.takeIf { it.active && conversation.roomConfig.parallel }
                if (roomRoster != null && teamTask != null) {
                    val carryOn = stringResource(R.string.room_team_carry_on)
                    me.rerere.rikkahub.ui.components.room.TeamTaskCard(
                        task = teamTask,
                        board = roomBoardTasks,
                        roster = roomRoster,
                        idle = loadingJob == null,
                        onEnd = { vm.endTeamTask() },
                        onCarryOn = { vm.handleMessageSend(listOf(UIMessagePart.Text(carryOn))) },
                        onTaskOrChat = { partOfTask -> vm.answerRoomChatOrTask(partOfTask) },
                    )
                }
                if (roomRoster != null && roomPresence.budgetStop) {
                    me.rerere.rikkahub.ui.components.room.RoomBudgetBar(
                        capText = me.rerere.rikkahub.ui.components.message.formatCost(
                            conversation.roomConfig.capUsd ?: me.rerere.rikkahub.room.RoomConfig.DEFAULT_DAILY_CAP_USD
                        ),
                        onRaise = { vm.raiseRoomBudget() },
                        onOnce = { vm.allowRoomOnce() },
                    )
                }
                // Rooms: the chips (Everyone · Decide · Whisper · Team task), then the armed mode's
                // bar, the reply bar or the To-line. Arming a mode and replying exclude each other.
                // (Only in rooms: reading the draft here redraws this bar on every keystroke.)
                if (roomRoster != null) {
                    me.rerere.rikkahub.ui.components.room.RoomComposerHead(
                        roster = roomRoster,
                        config = conversation.roomConfig,
                        social = roomSocial,
                        messages = conversation.currentMessages,
                        allowedOnce = roomPresence.allowedOnce,
                        draft = inputState.textContent.text.toString(),
                        armed = roomArm.mode,
                        onArm = { mode ->
                            roomReplyTo = null
                            roomArm.arm(mode)
                        },
                        onDisarm = roomArm::disarm,
                        reply = roomReplyTo,
                        onClearReply = { roomReplyTo = null },
                        onPick = { peer ->
                            // Picking a recipient rewrites the draft's leading mentions.
                            inputState.setMessageText(
                                me.rerere.rikkahub.room.RoomText.readdress(
                                    draft = inputState.textContent.text.toString(),
                                    members = roomRoster.members.map { it.id },
                                    names = roomRoster.members.associate { it.id to it.name },
                                    recipient = peer?.name,
                                ),
                            )
                        },
                    )
                }
                // A new message: in a room the armed mode goes out as its typed prefix would and
                // the reply with it, then both are spent (1:1 chats: neither is ever set).
                fun sendNewMessage() {
                    val outgoing = roomArm.send(inputState.getContents())
                    vm.handleMessageSend(
                        outgoing.parts,
                        replyTo = outgoing.whisperTo ?: roomReplyTo?.speakerId,
                        whisper = outgoing.whisperTo != null,
                        // The message he swiped, so the answer quotes that one, not her latest.
                        replyToMessage = roomReplyTo?.messageId?.takeIf { outgoing.whisperTo == null },
                    )
                    roomReplyTo = null
                }
                // A sub-agent's log: who did the work and for which chat, and Back; no composer.
                if (subAgentLog != null) {
                    me.rerere.rikkahub.ui.components.subagent.SubAgentLogBar(
                        info = subAgentLog,
                        onBack = { navController.popBackStack() },
                    )
                } else
                // Rooms: the composer says "Message the room".
                androidx.compose.runtime.CompositionLocalProvider(
                    me.rerere.rikkahub.ui.components.room.LocalRoomRoster provides roomRoster,
                ) {
                    ChatInput(
                        onStartVoiceMode = onStartVoiceMode,
                        voiceState = voiceState,
                        onStopVoiceMode = vm.voiceSession::stop,
                        onInterruptVoiceMode = vm.voiceSession::interruptSpeaking,
                        state = inputState,
                        messageQueue = messageQueue,
                        onRemoveQueuedMessage = vm::removeQueuedMessage,
                        onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                        onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                        onResumeMessageQueue = vm::resumeMessageQueue,
                        // A running chat reads with a one-row composer until it is tapped.
                        compactWhenIdle = conversation.messageNodes.isNotEmpty(),
                        // The edit banner names the message being edited.
                        editingLabel = inputState.editingMessage?.let { id ->
                            conversation.messageNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } }
                        }?.let { me.rerere.rikkahub.ui.components.ai.editingSnippet(it.toText()) },
                        loading = loadingJob != null,
                        settings = setting,
                        hazeState = hazeState,
                        completionProviders = completionProviders,
                        onCancelClick = {
                            vm.stopGeneration()
                        },
                        enableSearch = enableWebSearch,
                        researchDepth = researchDepth,
                        onUpdateSearchMode = { mode ->
                            val current = setting.getCurrentAssistant()
                            val model = setting.getCurrentChatModel()
                            // Research and Deep need the app's own search tools (deep_research).
                            vm.setResearchDepth(mode.researchDepth())
                            val appSearch = mode == SearchMode.LOCAL || mode.researchDepth() != null
                            vm.updateSettings { stored ->
                                stored.copy(
                                    assistants = stored.assistants.map { assistant ->
                                        if (assistant.id == current.id) {
                                            assistant.copy(enableWebSearch = appSearch)
                                        } else {
                                            assistant
                                        }
                                    },
                                    providers = if (model == null) {
                                        stored.providers
                                    } else {
                                        stored.providers.map { provider ->
                                            provider.editModel(
                                                model.copy(
                                                    tools = if (mode == SearchMode.BUILT_IN) {
                                                        model.tools + BuiltInTools.Search
                                                    } else {
                                                        model.tools - BuiltInTools.Search
                                                    }
                                                )
                                            )
                                        }
                                    },
                                )
                            }
                        },
                        onSendClick = {
                            // A room sends when at least one member has a model; else it asks for one.
                            val roomGate = vm.roomSendGate()
                            if (roomGate == false) {
                                toaster.show(
                                    resources.getString(R.string.room_choose_model_first),
                                    type = ToastType.Error,
                                )
                                openRoomModelForAll()
                                return@ChatInput
                            }
                            if (roomGate == null && currentChatModel == null) {
                                toaster.show(
                                    resources.getString(R.string.chat_select_model_first),
                                    type = ToastType.Error,
                                )
                                return@ChatInput
                            }
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                sendNewMessage()
                                scope.launch {
                                    delay(100.milliseconds)
                                    chatListState.requestScrollToItem(latestConversation.currentMessages.size + 5)
                                }
                            }
                            inputState.clearInput()
                        },
                        onSteerClick = {
                            if (!inputState.isEditing()) {
                                // A room never steers (ChatService refuses): it sends, with its mode and reply.
                                if (latestConversation.roomMode.isRoom) sendNewMessage() else vm.handleSteer(inputState.getContents())
                                inputState.clearInput()
                            }
                        },
                        onLongSendClick = {
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                val outgoing = roomArm.send(inputState.getContents())
                                vm.handleMessageSend(
                                    content = outgoing.parts,
                                    answer = false,
                                    replyTo = outgoing.whisperTo,
                                    whisper = outgoing.whisperTo != null,
                                )
                                scope.launch {
                                    chatListState.requestScrollToItem(latestConversation.currentMessages.size + 5)
                                }
                            }
                            inputState.clearInput()
                        },
                        // Switching the model applies to this chat at once; no follow-up prompt.
                        onUpdateChatModel = { model -> vm.setChatModel(model) },
                        onOpenModels = if (conversation.roomMode.isRoom) openRoomSheet else null,
                        onUpdateAssistant = { updated ->
                            vm.updateSettings { stored ->
                                stored.copy(
                                    assistants = stored.assistants.map { assistant ->
                                        if (assistant.id == updated.id) updated else assistant
                                    }
                                )
                            }
                        },
                        onUpdateSearchService = { index ->
                            vm.updateSettings { stored -> stored.copy(searchServiceSelected = index) }
                        },
                        onMoreClick = {
                            showFilesSheet = true
                        },
                        pickers = composerPickers,
                    )
                }
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            val researchProgress by me.rerere.rikkahub.data.ai.research.ResearchProgressBus.entries
                .collectAsStateWithLifecycle()
            val explainPrompt = stringResource(R.string.chat_explain_prompt)
            val selectModelFirst = stringResource(R.string.chat_select_model_first)
            val roomChooseModel = stringResource(R.string.room_choose_model_first)
            val quoteSink = remember(vm, inputState, explainPrompt, selectModelFirst, roomChooseModel, subAgentLog != null) {
                me.rerere.rikkahub.ui.context.QuoteSink(
                    onQuote = { raw ->
                        val quote = me.rerere.rikkahub.ui.context.formatQuote(raw)
                        inputState.setMessageText(
                            me.rerere.rikkahub.ui.context.composeQuotedText(quote, inputState.textContent.text.toString())
                        )
                        inputState.requestFocus()
                    },
                    onExplain = { raw ->
                        val question = me.rerere.rikkahub.ui.context.formatQuote(raw) + "\n\n" + explainPrompt
                        val roomGate = vm.roomSendGate()
                        if (logRefuses()) {
                            // A sub-agent's log: said in the toast, nothing sent.
                        } else if (roomGate == false) {
                            toaster.show(roomChooseModel, type = ToastType.Error)
                            openRoomModelForAll()
                        } else if (roomGate == null && vm.currentChatModel.value == null) {
                            toaster.show(selectModelFirst, type = ToastType.Error)
                        } else {
                            vm.handleMessageSend(listOf(me.rerere.ai.ui.UIMessagePart.Text(question)))
                        }
                    },
                )
            }
            CompositionLocalProvider(
                me.rerere.rikkahub.ui.context.LocalQuoteSink provides quoteSink,
                LocalImageEditAction provides imageEditHandler,
                // What an artifact saved from this screen belongs to.
                me.rerere.rikkahub.ui.context.LocalConversationId provides conversation.id.toString(),
                me.rerere.rikkahub.data.ai.research.LocalResearchProgress provides
                    researchProgress[conversation.id.toString()],
            ) {
            val memorySavedLabel = stringResource(R.string.chat_memory_saved)
            val memorySaveFailedLabel = stringResource(R.string.chat_memory_save_failed)
            val errorActions = remember(vm, setting) {
                me.rerere.rikkahub.ui.components.ui.ChatErrorActions(
                    onRetry = { error ->
                        vm.dismissError(error.id)
                        vm.retryLastTurn()
                    },
                    onSwitchModel = vm.nextFallbackModelId()?.let { next ->
                        { error ->
                            vm.dismissError(error.id)
                            vm.retryLastTurn(modelOverrideId = next)
                        }
                    },
                    onShrinkAndRetry = { error ->
                        vm.dismissError(error.id)
                        val window = setting.getCurrentChatModel()?.let { setting.resolveContextLength(it) }
                        scope.launch {
                            runCatching {
                                vm.handleCompressContext(
                                    additionalPrompt = "",
                                    targetTokens = setting.getContextCompactionTargetTokens(window),
                                    keepRecentMessages = 32,
                                ).await()
                            }
                            vm.retryLastTurn()
                        }
                    },
                )
            }
            val findColors = MaterialTheme.colorScheme
            val chatSearch = if (findOpen && findQuery.isNotBlank()) {
                me.rerere.rikkahub.ui.components.richtext.ChatSearchHighlight(
                    query = findQuery.trim(),
                    background = findColors.tertiaryContainer,
                    color = findColors.onTertiaryContainer,
                )
            } else {
                null
            }
            // Scroll to the shown match; in a long message, to the match itself, not its top.
            LaunchedEffect(findJump) {
                if (findJump == 0 || previewMode) return@LaunchedEffect
                val hit = findHitsList.getOrNull(findIndex) ?: return@LaunchedEffect
                val groupIndex = conversation.messageNodes.compactionGroupIndexOf(hit.nodeId)
                if (groupIndex < 0) return@LaunchedEffect
                // A search jump stays on the match even while a reply streams.
                chatFollow.onJump()
                chatListState.scrollToItem(groupIndex)
                val layout = chatListState.layoutInfo
                val item = layout.visibleItemsInfo.firstOrNull { it.index == groupIndex } ?: return@LaunchedEffect
                val viewport = layout.viewportEndOffset - layout.viewportStartOffset
                if (item.size > viewport / 2 && hit.textLength > 0) {
                    val target = item.size * hit.start.toFloat() / hit.textLength - viewport / 3f
                    if (target > 0f) chatListState.animateScrollBy(target)
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(
                me.rerere.rikkahub.ui.components.ui.LocalChatErrorActions provides errorActions,
                me.rerere.rikkahub.ui.components.richtext.LocalChatSearch provides chatSearch,
                me.rerere.rikkahub.ui.components.room.LocalRoomRoster provides roomRoster,
                me.rerere.rikkahub.ui.components.room.LocalRoomPresence provides roomPresence,
                me.rerere.rikkahub.ui.components.room.LocalRoomComposer provides roomComposerArm,
                me.rerere.rikkahub.ui.components.room.LocalRoomActions provides roomActions,
                me.rerere.rikkahub.ui.components.room.LocalRoomMessageLookup provides roomMessageLookup,
                // Rooms: under the open drawer the list's faces (a member still writing) hold still.
                me.rerere.rikkahub.ui.hooks.LocalMotionHeld provides
                    (me.rerere.rikkahub.ui.hooks.LocalMotionHeld.current || (roomRoster != null && !bigScreen && drawerState.isOpen)),
            ) {
            val chatLoaded = vm.conversationLoaded.collectAsStateWithLifecycle().value
            // Tells Android the app is fully drawn once the chat's messages are on screen, so
            // the system measures time to full display (adb: am start -W shows it).
            androidx.activity.compose.ReportDrawnWhen { chatLoaded }
            val newReplies = remember(conversation.messageNodes.size, vm.unreadSinceMs) {
                unreadMark(conversation.messageNodes, vm.unreadSinceMs)
            }
            // U7 - a new chat's start screen leads with what waits, is due or runs.
            val startRows = if (conversation.messageNodes.isEmpty()) rememberStartRows(conversation.id) else emptyList()
            ChatList(
                onReplySettled = onReplySettled,
                innerPadding = innerPadding,
                conversation = conversation,
                newReplies = newReplies,
                roomCatchUp = vm.roomCatchUp,
                onRoomCatchUpDone = vm::dismissCatchUp,
                startRows = startRows,
                onOpenStartRow = { row -> row.target?.let { navController.navigate(it) } },
                follow = chatFollow,
                conversationLoaded = chatLoaded,
                state = chatListState,
                loading = loadingJob != null,
                processingStatus = processingStatus,
                previewMode = previewMode,
                outlineQuery = findQuery,
                settings = setting,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                // A sub-agent's log takes none of these: each would start a turn in it.
                onRegenerate = {
                    if (!logRefuses()) vm.regenerateAtMessage(it)
                },
                onRegenerateWithModel = { message, modelId ->
                    if (!logRefuses()) vm.regenerateAtMessage(message, modelOverrideId = modelId)
                },
                onEdit = { if (!logRefuses()) inputState.startEditing(it.id, it.parts) },
                onContinue = { if (!logRefuses()) vm.continueLastReply() },
                onScheduleIt = {
                    if (!logRefuses()) vm.handleMessageSend(listOf(me.rerere.ai.ui.UIMessagePart.Text(scheduleItRequest)))
                },
                onShrinkNow = {
                    if (logRefuses()) return@ChatList
                    val window = setting.getCurrentChatModel()?.let { setting.resolveContextLength(it) }
                    vm.handleCompressContext(
                        additionalPrompt = "",
                        targetTokens = setting.getContextCompactionTargetTokens(window),
                        keepRecentMessages = 32,
                    )
                },
                onAskPanel = { message ->
                    // Phase 7 - ask the panel about any message (cap mirrors the service).
                    val prompt = message.toText().trim()
                    if (prompt.isNotEmpty()) vm.preparePanel(prompt.take(4000))
                },
                onForkMessage = {
                    scope.launch {
                        vm.forkMessage(message = it)
                            .onSuccess { fork -> navigateToChatPage(navController, chatId = fork.id) }
                            .onFailure { toaster.show(forkFailedLabel, type = ToastType.Error) }
                    }
                },
                onDelete = {
                    if (logRefuses()) return@ChatList
                    // Delete immediately; the undo bar below the chat is the safety net. A
                    // running reply is stopped first (the service does that), the same way
                    // an edit is, instead of refusing the delete. A long-press cue marks the
                    // destructive tap.
                    deleteHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    vm.deleteMessage(it)
                },
                onRememberMessage = { msg ->
                    vm.rememberMessage(msg) { ok ->
                        toaster.show(
                            if (ok) memorySavedLabel else memorySaveFailedLabel,
                            type = if (ok) ToastType.Success else ToastType.Error,
                        )
                    }
                },
                // The branch arrows: through the service, which clears a summary built on the old branch.
                onUpdateMessage = { newNode -> vm.selectBranch(newNode.id, newNode.selectIndex) },
                onClickStarterPrompt = { prompt ->
                    inputState.editingMessage = null
                    // Replace only an empty composer; never discard a typed
                    // draft (the pills also hide while the composer has content).
                    val existing = inputState.textContent.text.toString().trim()
                    if (existing.isEmpty()) {
                        inputState.setMessageText(prompt)
                    } else {
                        inputState.appendText(" " + prompt)
                    }
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                composerHasText = !inputState.isEmpty(),
                onJumpToMessage = { index ->
                    previewMode = false
                    scope.launch {
                        // Phase 10 R9b: `index` addresses messageNodes (the preview list
                        // walks them directly) while the chat list is indexed by
                        // compaction group - map through the same grouping the list uses.
                        val targetId = conversation.messageNodes.getOrNull(index)?.id
                        val groupIndex = if (targetId == null) 0 else {
                            conversation.messageNodes.compactionGroupIndexOf(targetId)
                                .coerceAtLeast(0)
                        }
                        chatFollow.onJump()
                        chatListState.requestScrollToItem(groupIndex)
                    }
                },
                onToolApproval = { toolCallId, approved, reason, scope, toolName ->
                    vm.handleToolApproval(toolCallId, approved, reason, scope, toolName)
                },
                onToolAnswer = { toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer)
                },
                onRerunTool = { toolCallId ->
                    vm.rerunTool(toolCallId)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node)
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateConversation(conversation.copy(customSystemPrompt = newPrompt))
                    vm.saveConversationAsync()
                },
                onReplyTo = { message ->
                    val speaker = message.speakerId ?: (conversation.roomHostId ?: conversation.assistantId)
                    // Replying to a private answer stays private.
                    if (me.rerere.rikkahub.room.RoomProjection.whisperFor(message, conversation.roomHostId ?: conversation.assistantId) != null) {
                        roomReplyTo = null
                        roomArm.arm(me.rerere.rikkahub.room.RoomComposerMode.Whisper(speaker))
                        return@ChatList
                    }
                    // A reply takes a public mode's place (one bar above the composer); an armed
                    // whisper stays, so the private draft never goes to the whole room.
                    if (!roomArm.yieldToReply()) return@ChatList
                    roomReplyTo = me.rerere.rikkahub.ui.components.room.RoomReplyTarget(
                        messageId = message.id,
                        speakerId = speaker,
                        snippet = message.toText().replace('\n', ' ').take(120),
                    )
                },
                onRoomContinue = {
                    if (!vm.continueRoomHops()) toaster.show(resources.getString(R.string.room_busy_try_after_round))
                },
                onRoomStop = { vm.dismissRoomHops() },
                onRoomDecide = { question ->
                    // Arms Decide (as the chip above the composer does) with the round's question in the draft.
                    inputState.editingMessage = null
                    inputState.setMessageText(
                        me.rerere.rikkahub.room.RoomDecide.draft(question, inputState.textContent.text.toString()),
                    )
                    roomReplyTo = null
                    roomArm.arm(me.rerere.rikkahub.room.RoomComposerMode.Decide)
                },
                roomClaims = roomClaims,
                roomSocial = roomSocial,
            )
            }
            }
        }

        // SOTA round - image edit prompt dialog (see imageEditHandler above).
    imageEditTarget?.let { target ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { imageEditTarget = null },
            title = { Text(stringResource(R.string.image_edit_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.image_edit_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AppTextField(
                        value = imageEditPrompt,
                        onValueChange = { imageEditPrompt = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.image_edit_placeholder)) },
                    )
                }
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        val prompt = imageEditPrompt
                        imageEditTarget = null
                        vm.editImageMessage(target, prompt)
                    },
                    enabled = imageEditPrompt.isNotBlank(),
                ) { Text(stringResource(R.string.image_edit_send)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { imageEditTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showFilesSheet) {
            ChatFilesPickerSheet(
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onStartVoiceMode = onStartVoiceMode,
                onDismiss = { showFilesSheet = false },
                composerOptions = {
                    ComposerOptions(
                        settings = setting,
                        enableSearch = enableWebSearch,
                        researchDepth = researchDepth,
                        onOpen = { picker ->
                            showFilesSheet = false
                            // In a room the model and thinking are picked for everyone in it.
                            when {
                                roomPicks != null && picker == ComposerPicker.Model -> openRoomModelForAll()
                                roomPicks != null && picker == ComposerPicker.Reasoning -> {
                                    showRoomReasoning = true
                                }
                                else -> composerPickers.show(picker)
                            }
                        },
                        room = roomPicks,
                    )
                },
            )
        }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onStartVoiceMode: () -> Unit,
    onDismiss: () -> Unit,
    composerOptions: @Composable () -> Unit,
) {
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }

    fun dismissAll() {
        showInjectionSheet = false
        showCompressDialog = false
        onDismiss()
    }

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    AppBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
    ) {
        FilesPicker(
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onCompressContext = { additionalPrompt, targetTokens, keepRecentMessages ->
                vm.handleCompressContext(additionalPrompt, targetTokens, keepRecentMessages)
            },
            onUpdateAssistant = { updated ->
                vm.updateSettings { stored ->
                    stored.copy(
                        assistants = stored.assistants.map { assistant ->
                            if (assistant.id == updated.id) updated else assistant
                        }
                    )
                }
            },
            onUpdateConversation = {
                vm.updateConversation(it)
                vm.saveConversationAsync()
            },
            showInjectionSheet = showInjectionSheet,
            onShowInjectionSheetChange = { showInjectionSheet = it },
            showCompressDialog = showCompressDialog,
            onShowCompressDialogChange = { showCompressDialog = it },
            onDismiss = { dismissAll() },
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickImage = attachmentPickerActions.onPickImage,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onPickFile = attachmentPickerActions.onPickFile,
            composerOptions = composerOptions,
            onStartVoiceMode = if (
                setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    dismissAll()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onStartVoiceMode()
                }
            } else null,
        )
    }
}

/**
 * The slim header: the menu, the title over "assistant · model ⌄", and the new-chat disc. Search,
 * Ask the panel, Share, Export, Pin, Lock and Delete live in the title's sheet (ChatTitleSheet).
 * In a room [roomTitle] stands in for the title and its line.
 */
@Composable
private fun TopBar(
    settings: Settings,
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    onNewChat: () -> Unit,
    onQuickCompress: () -> Unit,
    onOpenChatOptions: () -> Unit,
    /** Null in a sub-agent's read-only log: the model line is then plain text. */
    onOpenModelPicker: (() -> Unit)?,
    onUpdateSettings: (Settings) -> Unit = {},
    /** U1 - how many other chats wait on the owner; the orb before the title opens them. */
    waitingElsewhere: Int = 0,
    onOpenWaiting: () -> Unit = {},
    /** Rooms: the room's faces, name and live line, in place of the chat's title. */
    roomTitle: (@Composable () -> Unit)? = null,
    /** Rooms (C3): an aside's Done, in place of the new-chat button; null outside an aside. */
    onAsideDone: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val activity = LocalActivity.current as ComponentActivity
    val codexAccountRepository = koinInject<CodexAccountRepository>()
    val codexAccounts by codexAccountRepository.accounts.collectAsStateWithLifecycle()
    var showCodexUsageSheet by rememberSaveable { mutableStateOf(false) }
    var showContextSheet by rememberSaveable { mutableStateOf(false) }
    // The assistant name in the header switches assistant, as the sidebar's name does.
    var showAssistantPicker by rememberSaveable { mutableStateOf(false) }
    me.rerere.rikkahub.ui.components.ai.AssistantPickerHost(
        settings = settings,
        onUpdateSettings = onUpdateSettings,
        show = showAssistantPicker,
        onDismiss = { showAssistantPicker = false },
    )
    // SOTA round C - context meter: measured input tokens of the last assistant turn
    // against the resolved window; the danger threshold follows the auto-compaction
    // setting when it is percent-based.
    val meterDangerPercent = if (
        settings.enableAutoCompaction &&
        settings.autoCompactionThresholdMode == AutoCompactionThresholdMode.PERCENT
    ) {
        settings.autoCompactionThresholdPercent
    } else {
        ContextUsage.DEFAULT_DANGER_PERCENT
    }
    // This ran on every recomposition of the top bar, which the
    // stream drives once per chunk: asReversed() allocated a reversed view, .map allocated a copy
    // of every node's message wrapper, and only then did firstOrNull short-circuit. In a 300-node
    // conversation that was ~300 allocations per frame. The token figure comes from the shared
    // helper (same one the size warning uses) and the window is resolved once per settings object.
    // The figure itself is a zero-allocation walk (lastAssistantInputTokens), so it can be read
    // directly; only the window resolution - which walks model metadata - is memoised.
    val resolvedWindow = remember(settings) {
        settings.getCurrentChatModel()?.let { settings.resolveContextLength(it) }
    }
    // What this chat has cost so far, shown beside the context meter. Keyed on what prices it
    // (each message's usage and model), not on the nodes: streamed text changes them on every
    // chunk, and the whole chat was re-priced each time.
    val costKey = chatCostKey(conversation)
    // What this chat's sub-agents spent is part of what it cost.
    val childCost = me.rerere.rikkahub.ui.components.subagent.rememberSubAgentChildCost(conversation.id, costKey) { id ->
        settings.findModelById(id)
    }
    val chatCost = remember(costKey, settings, childCost) {
        // Every version of every message: a regenerated answer was paid for too.
        val own = me.rerere.rikkahub.data.ai.cost.conversationCost(conversation.messageNodes.flatMap { it.messages }) { id ->
            settings.findModelById(id)
        }
        me.rerere.rikkahub.ui.components.subagent.plusChildCost(own, childCost)?.takeIf { it.usd > 0.0 }
    }
    // "~" marks a cost worked out from list prices rather than reported.
    val chatCostText = chatCost?.let { (if (it.estimated) "~" else "") + me.rerere.rikkahub.data.ai.cost.CostEngine.formatUsd(it.usd) }
    val promptTokens = lastAssistantInputTokens(conversation)
    val contextUsage = remember(promptTokens, resolvedWindow, meterDangerPercent) {
        ContextUsage.compute(
            promptTokens = promptTokens,
            windowTokens = resolvedWindow,
            warnPercent = ContextUsage.DEFAULT_WARN_PERCENT,
            dangerPercent = meterDangerPercent,
        )
    }

    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!bigScreen) {
                    IconButton(
                        onClick = {
                            scope.launch { drawerState.open() }
                        }
                    ) {
                        Icon(HugeIcons.Menu03, stringResource(R.string.menu))
                    }
                }
                // U1 - something in another chat waits on the owner: an amber orb before the title.
                if (waitingElsewhere > 0) {
                    me.rerere.rikkahub.ui.components.waiting.WaitingOrbButton(count = waitingElsewhere, onClick = onOpenWaiting)
                }
            }
        },
        title = roomTitle ?: {
            val model = settings.getCurrentChatModel()
            val provider = model?.findProvider(providers = settings.providers, checkOverwrite = false)
            val assistantName = settings.getCurrentAssistant().name
                .ifBlank { stringResource(R.string.assistant_page_default_assistant) }
            val codexUsage = if (provider is ProviderSetting.Codex) codexUsageSnapshot(codexAccounts) else null
            ChatHeaderTitle(
                title = conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) },
                subtitle = assistantName,
                modelName = if (model != null && provider != null) prettyModelName(model.displayName, model.modelId) else null,
                onAssistantClick = { showAssistantPicker = true },
                meterPercent = contextUsage?.takeIf { it.windowTokens != null }?.percent,
                isEphemeral = conversation.isEphemeral,
                isFork = isForkTitle(conversation.title),
                codexFull = if (provider is ProviderSetting.Codex) {
                    codexUsageCompactText(usage = codexUsage, label = codexWindowShortLabels())
                } else {
                    null
                },
                codexShort = if (provider is ProviderSetting.Codex) {
                    codexUsagePrimaryText(usage = codexUsage, label = codexWindowShortLabels())
                } else {
                    null
                },
                meter = contextUsage?.let { usage ->
                    if (usage.windowTokens != null) {
                        stringResource(R.string.chat_context_meter_percent, usage.percent)
                    } else {
                        stringResource(R.string.chat_context_meter_tokens, ContextUsage.formatTokens(usage.usedTokens))
                    }
                }.let { context ->
                    listOfNotNull(context, chatCostText).joinToString(" · ").ifEmpty { null }
                },
                cost = chatCostText.takeIf { headerCostVisible(chatCost?.usd) },
                meterLevel = contextUsage?.level,
                onOpenOptions = onOpenChatOptions,
                onSubtitleClick = onOpenModelPicker,
                onCodexClick = { showCodexUsageSheet = true },
                onMeterClick = { showContextSheet = true },
            )
        },
        actions = {
            // An aside ends with Done (it goes back to its room), not with a new chat.
            if (onAsideDone != null) {
                AppQuietButton(onClick = onAsideDone, accent = true) {
                    Text(stringResource(R.string.room_aside_done))
                }
            } else Surface(
                onClick = onNewChat,
                shape = CircleShape,
                color = MaterialTheme.appSurfaces.raised,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    // A new chat is a speech bubble with a plus; the composer's "+" attaches.
                    Icon(HugeIcons.BubbleChatAdd, stringResource(R.string.chat_page_new_message), modifier = Modifier.size(20.dp))
                }
            }
        },
    )

    // Codex plan usage: the header chip opens this sheet; refresh re-fetches /wham/usage.
    if (showCodexUsageSheet) {
        CodexUsageSheet(
            accounts = codexAccounts,
            onRefresh = {
                scope.launch {
                    codexAccounts.filter { it.enabled }.forEach { account ->
                        runCatching { codexAccountRepository.refreshAccount(account.id) }
                            .onFailure { failure ->
                                toaster.show(
                                    failure.message ?: activity.getString(R.string.codex_refresh_failed),
                                    type = ToastType.Error,
                                )
                            }
                    }
                }
            },
            onDismiss = { showCodexUsageSheet = false },
        )
    }

    // SOTA round C - the meter chip opens this detail dialog with a one-tap compress.
    if (showContextSheet && contextUsage != null) {
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showContextSheet = false },
            title = { Text(stringResource(R.string.chat_context_sheet_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (chatCostText != null) {
                        Text(stringResource(R.string.chat_context_sheet_cost, chatCostText))
                    }
                    if (contextUsage.windowTokens != null) {
                        Text(
                            stringResource(
                                R.string.chat_context_sheet_body,
                                ContextUsage.formatTokens(contextUsage.usedTokens),
                                ContextUsage.formatTokens(contextUsage.windowTokens),
                                contextUsage.percent,
                            )
                        )
                    } else {
                        Text(
                            stringResource(
                                R.string.chat_context_window_unknown,
                                ContextUsage.formatTokens(contextUsage.usedTokens),
                            )
                        )
                    }
                    Text(
                        if (
                            settings.enableAutoCompaction &&
                            settings.autoCompactionThresholdMode == AutoCompactionThresholdMode.PERCENT
                        ) {
                            stringResource(R.string.chat_context_auto_compact_on, settings.autoCompactionThresholdPercent)
                        } else {
                            stringResource(R.string.chat_context_auto_compact_off)
                        }
                    )
                }
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        showContextSheet = false
                        onQuickCompress()
                    }
                ) {
                    Text(stringResource(R.string.chat_context_compress_now))
                }
            },
            dismissButton = {
                AppQuietButton(onClick = { showContextSheet = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}


/**
 * The sheet under the chat title: rename, memory, room and wallpaper, plus the actions that left
 * the header (search, ask the panel, share, export, pin, lock and delete). An empty chat offers
 * only what can act on it.
 */
@Composable
private fun ChatTitleSheet(
    conversation: Conversation,
    settings: Settings,
    vm: ChatVM,
    onDismiss: () -> Unit,
    onSearch: () -> Unit,
    onAskPanel: () -> Unit,
    onOpenWallpaper: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = LocalActivity.current as ComponentActivity)
    val context = LocalContext.current
    val lockChat = rememberLockChatAction()
    val hasMessages = conversation.messageNodes.isNotEmpty()
    val youLabel = stringResource(R.string.chat_share_you)
    val assistantLabel = settings.assistants.firstOrNull { it.id == conversation.assistantId }?.name
        ?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.assistant_page_default_assistant)
    ChatOptionsSheet(
        conversation = conversation,
        settings = settings,
        onDismiss = onDismiss,
        // Renaming an empty chat is allowed too.
        onRename = { drawerVm.requestRenameConversation(conversation) },
        onSetMemoryOverride = vm::setConversationMemoryEnabled,
        onOpenRoom = { vm.openRoomSheet() },
        onOpenWallpaper = onOpenWallpaper,
        onSearch = onSearch.takeIf { hasMessages },
        onAskPanel = onAskPanel,
        onShare = if (hasMessages) {
            {
                // The whole chat as plain text, to any app.
                val names = settings.assistants.associate { it.id to it.name }
                val text = chatShareText(
                    title = conversation.title,
                    messages = conversation.messageNodes.visibleInChat().map { it.currentMessage },
                    userLabel = settings.displaySetting.userNickname.ifBlank { youLabel },
                    assistantLabel = { message ->
                        message.speakerId?.let { names[it] }?.takeIf { it.isNotBlank() } ?: assistantLabel
                    },
                )
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_SUBJECT, conversation.title)
                    putExtra(android.content.Intent.EXTRA_TEXT, text)
                }
                context.startActivity(android.content.Intent.createChooser(send, null))
            }
        } else {
            null
        },
        onExport = onExport.takeIf { hasMessages },
        onTogglePin = if (hasMessages) {
            { vm.updatePinnedStatus(conversation) }
        } else {
            null
        },
        onLock = if (hasMessages) {
            { lockChat(conversation.id) }
        } else {
            null
        },
        onDelete = onDelete.takeIf { hasMessages },
    )
}

@Composable
private fun DeleteUndoBar(
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
    @androidx.annotation.StringRes message: Int = R.string.chat_delete_undo_message,
) {
    Surface(
        color = MaterialTheme.appSurfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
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
            Text(
                text = stringResource(message),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            AppQuietButton(onClick = onUndo, accent = true) {
                Text(stringResource(R.string.chat_delete_undo_action))
            }
        }
    }
}

@Composable
private fun RegenDiffBar(onView: () -> Unit, onDismiss: () -> Unit) {
    Surface(
        color = MaterialTheme.appSurfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .softShadow(MaterialTheme.shapes.medium),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.chat_regen_diff_hint),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppQuietButton(onClick = onView, accent = true) {
                Text(stringResource(R.string.chat_regen_diff_view))
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.cancel),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun RegenDiffDialog(chunks: List<DiffChunk>, onDismiss: () -> Unit) {
    // One flowing text: removed words struck through on soft red, added words underlined on the
    // soft accent, each in its place in the sentence.
    val removed = SpanStyle(
        color = MaterialTheme.colorScheme.onErrorContainer,
        background = MaterialTheme.colorScheme.errorContainer,
        textDecoration = TextDecoration.LineThrough,
    )
    val added = SpanStyle(
        color = MaterialTheme.appSurfaces.onAccentContainer,
        background = MaterialTheme.appSurfaces.accentContainer,
        textDecoration = TextDecoration.Underline,
    )
    val diffText = remember(chunks, removed, added) { diffAnnotatedString(chunks, removed, added) }
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_regen_diff_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = diffText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.diff_dialog_done))
            }
        },
    )
}

/** U6 - how long the first scroll waits for the read marks before it opens without them. */
private const val UNREAD_MARKS_WAIT_MS = 500L

/** How long the finish haptic waits for the list's finish beat before it ticks anyway. */
private const val REPLY_SETTLED_WAIT_MS = 4_000L

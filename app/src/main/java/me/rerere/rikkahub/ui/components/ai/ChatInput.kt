package me.rerere.rikkahub.ui.components.ai

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.hugeicons.stroke.ArrowExpand01
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.ai.core.ReasoningLevel
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.blur.material3.Material3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRStatus
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.getQuickMessagesOfAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionContext
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkahub.ui.components.ai.completion.QuickMessageCompletionProvider
import me.rerere.rikkahub.ui.components.ui.KeepScreenOn
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.SoundEffectPlayer
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.chatColumnWidth
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.foundation.layout.requiredSize

@Composable
fun ChatInput(
    state: ChatInputState,
    loading: Boolean,
    settings: Settings,
    hazeState: HazeState,
    enableSearch: Boolean,
    onUpdateSearchMode: (SearchMode) -> Unit,
    modifier: Modifier = Modifier,
    /** Research upgrade R3.1 - the depth picked for the next message ("research" | "deep"), or null. */
    researchDepth: String? = null,
    completionProviders: List<ChatCompletionProvider> = emptyList(),
    onUpdateChatModel: (Model) -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onMoreClick: () -> Unit,
    onCancelClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
    /** E1 - sends the typed text into the running task; null keeps the queue-only arrow. */
    onSteerClick: (() -> Unit)? = null,
    messageQueue: MessageQueueState = MessageQueueState(),
    onRemoveQueuedMessage: (Uuid) -> Unit = {},
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage? = { null },
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>?) -> Unit = { _, _ -> },
    onResumeMessageQueue: () -> Unit = {},
    onStartVoiceMode: (() -> Unit)? = null,
    voiceState: VoiceSessionState = VoiceSessionState(),
    onStopVoiceMode: () -> Unit = {},
    /** Session-level interrupt; falls back to a bare TTS stop. */
    onInterruptVoiceMode: (() -> Unit)? = null,
    /** The model, search and thinking pickers; the page opens them from the "+" sheet and the header. */
    pickers: ComposerPickerState = rememberComposerPickerState(),
    /** Rooms: each agent has its own model, so "model" opens the room's member list instead. */
    onOpenModels: (() -> Unit)? = null,
    /**
     * A chat with messages: while the field is empty and not focused the composer is one row,
     * "+", the field, the mic and send. Focusing it opens the full composer with the model chip.
     */
    compactWhenIdle: Boolean = false,
    /** The start of the message being edited, for the edit banner; null says only "Editing". */
    editingLabel: String? = null,
) {
    val toaster = LocalToaster.current
    val assistant = settings.getCurrentAssistant()
    val inputHazeStyle = HazeBlurStyle.Material3 {
        blurRadius(12.dp)
    }

    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val containerShape = MaterialTheme.shapes.extraLarge
    val modelListState = rememberModelListState(
        modelId = assistant.chatModelId ?: settings.chatModelId,
        providers = settings.providers,
        type = ModelType.CHAT,
    )

    // SOTA plan 4.2 - "/" completion over quick messages; always-on provider.
    val allCompletionProviders = remember(completionProviders, settings.quickMessages, assistant.quickMessageIds) {
        completionProviders + QuickMessageCompletionProvider(settings.getQuickMessagesOfAssistant(assistant))
    }

    // The round button's taps, shared with the keyboard's Send: a tap on Stop right after either
    // kind of send is the second tap of a double tap, not a Stop (sendButtonTap).
    val sendTaps = remember { SendTaps() }

    fun sendMessage() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        // The button shows STOP whenever a turn is running (the
        // old `&& state.isEmpty()` made stop unreachable while typing); the routing follows
        // the icon. Sending during a running turn stays available via long-press
        // (sendMessageWithoutAnswer -> onLongSendClick). The button itself drops a Stop right
        // after its own Send, and a tap that went down on the other face (SendButton).
        if (loading) onCancelClick() else onSendClick()
    }

    // The keyboard's Send action is a SEND, not a stop: it
    // routes straight to onSendClick, so a follow-up typed while a turn is running is
    // submitted (ChatService enqueues it) instead of silently killing the in-flight answer.
    // The stop-when-running branch above stays exclusive to the button, whose icon shows
    // STOP at that moment.
    fun sendMessageFromIme() {
        // A follow-up queued during a reply keeps the keyboard up for the next one.
        if (!loading) {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
        }
        sendTaps.keyboardSend(loading)
        onSendClick()
    }

    fun sendMessageWithoutAnswer() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onCancelClick() else onLongSendClick()
    }

    val researchMsg = stringResource(
        R.string.research_depth_next_message,
        stringResource(R.string.search_picker_research_title),
    )
    val deepMsg = stringResource(
        R.string.research_depth_next_message,
        stringResource(R.string.search_picker_deep_title),
    )

    fun updateSearchMode(mode: SearchMode) {
        onUpdateSearchMode(mode)
        // The "+" sheet shows on and off; only the one-message modes say what comes next.
        when (mode) {
            SearchMode.RESEARCH -> toaster.show(message = researchMsg, duration = 1.seconds, type = ToastType.Success)
            SearchMode.DEEP -> toaster.show(message = deepMsg, duration = 1.seconds, type = ToastType.Success)
            else -> Unit
        }
    }

    fun updateReasoningLevel(level: ReasoningLevel) {
        onUpdateAssistant(assistant.copy(reasoningLevel = level))
    }

    var isFullScreen by remember { mutableStateOf(false) }
    val showExpand by remember(state) { derivedStateOf { isLongDraft(state.textContent.text) } }

    val asr = LocalASRState.current
    val asrState by asr.state.collectAsStateWithLifecycle()
    var voiceHintShown by rememberSharedPreferenceBoolean(VOICE_HINT_SHOWN_KEY)
    val voiceHint = stringResource(R.string.chat_input_voice_mode_hint)
    val hapticFeedback = LocalHapticFeedback.current
    val soundEffectPlayer: SoundEffectPlayer = koinInject()
    LaunchedEffect(Unit) {
        soundEffectPlayer.preload(R.raw.asr_start, R.raw.asr_stop)
    }
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permissionState = asrPermission)
    var asrBaseText by remember { mutableStateOf("") }
    LaunchedEffect(asrState.status) {
        when (asrState.status) {
            ASRStatus.Listening -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                soundEffectPlayer.play(R.raw.asr_start)
            }

            ASRStatus.Stopping -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                soundEffectPlayer.play(R.raw.asr_stop)
            }

            else -> {}
        }
    }
    // Keyed on the nonce: two identical consecutive errors must
    // toast twice (the old message-only key swallowed the second).
    LaunchedEffect(asrState.errorNonce) {
        asrState.errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            toaster.show(message = message, type = ToastType.Error)
        }
    }

    Surface(
        color = Color.Transparent,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
        Column(
            modifier = modifier
                // Shared outer width cap with the transcript; bounded before the
                // inset/padding chain so wide screens center one column.
                .chatColumnWidth()
                .testTag("chat_composer_container")
                // Phase 10 R9c: nav-bar padding FIRST, then IME. Reversed order summed the
                // two insets under an open keyboard (keyboard height + nav bar height); this
                // order consumes the nav inset first so imePadding measures its remainder.
                .navigationBarsPadding()
                .imePadding()
                // The card's soft shadow reaches 10dp above it and 22dp below, and the
                // transparent Surface around this column clips: keep that room inside it.
                // Below, the system bars usually give it; this tops it up to 22dp only where
                // the insets consumed above are smaller than 12dp.
                .windowInsetsPadding(WindowInsets(bottom = 12.dp))
                .padding(horizontal = 10.dp)
                .padding(top = 10.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MessageQueuePanel(
                state = messageQueue,
                onRemove = onRemoveQueuedMessage,
                onBeginEdit = onBeginEditQueuedMessage,
                onFinishEdit = onFinishEditQueuedMessage,
                onResume = onResumeMessageQueue,
            )
            Surface(
                modifier = Modifier
                    .softShadow(containerShape)
                    .fillMaxWidth()
                    .clip(containerShape)
                    .then(
                        if (settings.displaySetting.enableBlurEffect) Modifier.hazeBlur(
                            input = HazeInput.Sources(hazeState),
                            style = inputHazeStyle,
                        )
                        else Modifier
                    ),
                shape = containerShape,
                tonalElevation = 0.dp,
                // softShadow draws the dark-mode hairline; the card carries no outline of its own.
                border = null,
                color = if (settings.displaySetting.enableBlurEffect) Color.Transparent else MaterialTheme.appSurfaces.card,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (voiceState.phase != VoicePhase.Off) {
                        val voiceTtsState = LocalTTSState.current
                        VoiceModeRow(
                            state = voiceState,
                            onStop = onStopVoiceMode,
                            onRetry = { onStartVoiceMode?.invoke() },
                            // SOTA round C - interrupt playback while the voice session is
                            // speaking; the session loop unblocks and reopens the mic.
                            onInterrupt = onInterruptVoiceMode ?: { voiceTtsState.stop() },
                        )
                        androidx.compose.material3.HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                    if (state.messageContent.isNotEmpty()) {
                        MediaFileInputRow(state = state)
                    }

                    // A long draft gets the expand icon in the bottom row, beside the mic: the box
                    // keeps its height (a row of its own above the field made it jump at line 3).

                    // The field on its own full-width line; under it "+", the model chip, the mic
                    // and send (the text used to squeeze between the buttons). Idle in a running
                    // chat it all folds into one row (ComposerRows).
                    // The header picks the model; the composer chip picks how hard it thinks (only
                    // for a model that can reason).
                    val chipCanReason = settings.getCurrentChatModel()?.abilities
                        ?.contains(me.rerere.ai.provider.ModelAbility.REASONING) == true
                    val chipLevel = shownReasoningLevel(
                        assistant.reasoningLevel,
                        onDevice = settings.getCurrentChatModel()?.isOnDevice(settings) == true,
                    ).label()
                    TextInputRow(
                        state = state,
                        completionProviders = allCompletionProviders,
                        onSendMessage = { sendMessageFromIme() },
                        loading = loading,
                        isFullScreen = isFullScreen,
                        onFullScreenChange = { isFullScreen = it },
                        compactWhenIdle = compactWhenIdle && voiceState.phase == VoicePhase.Off,
                        editingLabel = editingLabel,
                        plus = { ComposerPlusButton(onClick = onMoreClick) },
                        chip = {
                            if (chipCanReason) {
                                ComposerReasoningChip(
                                    level = chipLevel,
                                    onClick = { pickers.show(ComposerPicker.Reasoning) },
                                )
                            }
                        },
                        trailing = {
                            AnimatedVisibility(
                                visible = showExpand,
                                enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.8f),
                                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.8f),
                            ) {
                                IconButton(onClick = { isFullScreen = true }) {
                                    Icon(
                                        imageVector = HugeIcons.ArrowExpand01,
                                        contentDescription = stringResource(R.string.chat_input_fullscreen),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (!voiceState.isActive && (asrState.isAvailable || asrState.isRecording)) {
                                var micMenuOpen by remember { mutableStateOf(false) }
                                Box {
                                MicMenu(
                                    expanded = micMenuOpen,
                                    current = assistant.micLanguage,
                                    onDismissRequest = { micMenuOpen = false },
                                    onStartVoiceMode = onStartVoiceMode,
                                    // Remembered per assistant; the mic picks it up for its next start.
                                    onPickLanguage = { code -> onUpdateAssistant(assistant.copy(micLanguage = code)) },
                                )
                                AsrButton(
                                    state = asrState,
                                    // Long-press: voice mode and the mic's language.
                                    onLongClick = { micMenuOpen = true },
                                    onClick = {
                                        if (onStartVoiceMode != null && !voiceHintShown) {
                                            voiceHintShown = true
                                            toaster.show(message = voiceHint, duration = 4.seconds)
                                        }
                                        when (asrState.status) {
                                            ASRStatus.Listening -> asr.stop()
                                            ASRStatus.Idle, ASRStatus.Error -> {
                                                if (!asrPermission.allRequiredPermissionsGranted) {
                                                    asrPermission.requestPermissions()
                                                } else {
                                                    asrBaseText = state.textContent.text.toString()
                                                    asr.start { transcript ->
                                                        val spacer =
                                                            if (asrBaseText.isBlank() || transcript.isBlank()) "" else " "
                                                        state.setMessageText(asrBaseText + spacer + transcript)
                                                    }
                                                }
                                            }

                                            ASRStatus.Connecting, ASRStatus.Stopping -> {}
                                        }
                                    }
                                )
                                }
                            }

                            if (loading) {
                                KeepScreenOn()
                            }

                            // Send stays in place beside the mic, faded while there is nothing to
                            // send; it used to appear only once something was typed.
                            AnimatedVisibility(
                                visible = !asrState.isRecording,
                                enter = fadeIn(tween(160)) + scaleIn(initialScale = 0.8f),
                                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.8f),
                            ) {
                                ComposerSendControls(
                                    loading = loading,
                                    empty = state.isEmpty(),
                                    onPrimary = { sendMessage() },
                                    onQueue = { sendMessageFromIme() },
                                    onSteer = onSteerClick?.let { steer -> { steer() } },
                                    onLongClick = { sendMessageWithoutAnswer() },
                                    editing = state.isEditing(),
                                    taps = sendTaps,
                                )
                            }
                        },
                    )
                }
            }
            }
        }
    }

    val chatModel = settings.getCurrentChatModel()
    LaunchedEffect(pickers.current) {
        if (pickers.current == ComposerPicker.Model) {
            if (onOpenModels != null) onOpenModels() else modelListState.open()
            pickers.dismiss()
        }
    }
    when (pickers.current) {
        ComposerPicker.Search -> SearchPickerSheet(
            enableSearch = enableSearch,
            settings = settings,
            researchDepth = researchDepth,
            onUpdateSearchMode = { mode -> updateSearchMode(mode) },
            onUpdateSearchService = onUpdateSearchService,
            model = chatModel,
            onDismissRequest = { pickers.dismiss() },
        )

        ComposerPicker.Reasoning -> ReasoningPicker(
            reasoningLevel = shownReasoningLevel(assistant.reasoningLevel, onDevice = chatModel?.isOnDevice(settings) == true),
            onDismissRequest = { pickers.dismiss() },
            onUpdateReasoningLevel = { updateReasoningLevel(it) },
            scopeNote = stringResource(R.string.reasoning_picker_scope_assistant),
        )

        ComposerPicker.Model, null -> Unit
    }

    ModelListSheet(
        state = modelListState,
        onSelect = onUpdateChatModel,
    )
}

@Composable
internal fun SendButton(
    loading: Boolean,
    empty: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Its taps and its last send; the composer shares them with the keyboard's Send. */
    taps: SendTaps = remember { SendTaps() },
) {
    // Stop is reachable whenever a turn runs, not only on an
    // empty draft; typing during generation keeps the stop affordance (send-without-answer
    // stays on long-press).
    val showStop = loading
    // The send/stop morph animates instead of jumping between states.
    val containerColor by animateColorAsState(
        targetValue = when {
            // Stop is a neutral raised disc (Claude app style): red is kept for delete and
            // overwrite only (ui-layout.md), and a red disc read as an error mid-reply.
            showStop -> MaterialTheme.appSurfaces.raised
            empty -> MaterialTheme.appSurfaces.raised
            else -> MaterialTheme.colorScheme.primary
        },
        label = "sendContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            // Ink on the raised disc: white was about 1.2:1 on light paper.
            showStop -> MaterialTheme.colorScheme.onSurface
            empty -> MaterialTheme.colorScheme.onSurfaceVariant
            // A white arrow on the accent disc, as the Claude app draws it.
            else -> Color.White
        },
        label = "sendContent",
    )
    // Haptic vocabulary: a send/stop tap confirms with the same cue.
    val haptics = rememberAppHaptics()
    // How the button was drawn when the finger went down, and when (see sendButtonTap).
    val drawnStop by androidx.compose.runtime.rememberUpdatedState(showStop)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            // A 40dp disc, the size of "+" and the mic, inside a 48dp touch target. requiredSize:
            // a crowded row used to squeeze the 48dp box into an oval.
            .requiredSize(48.dp)
            .testTag("chat_send_button")
            .clip(CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    taps.stopAtDown = drawnStop
                    taps.downAt = down.uptimeMillis
                }
            }
            .combinedClickable(
                enabled = showStop || !empty,
                onClick = {
                    val action = sendButtonTap(taps.stopAtDown, drawnStop, downAt = taps.downAt, sentAt = taps.sentAt)
                    val downAt = taps.downAt
                    taps.stopAtDown = null
                    taps.downAt = -1L
                    if (action != PrimaryTap.IGNORE) {
                        if (action == PrimaryTap.SEND) taps.sentAt = downAt
                        haptics.confirm()
                        onClick()
                    }
                },
                onLongClick = onLongClick,
            )
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = containerColor,
            content = {},
        )
        AnimatedContent(
            targetState = showStop,
            transitionSpec = {
                (fadeIn(tween(150)) + scaleIn(initialScale = 0.7f)) togetherWith
                    (fadeOut(tween(120)) + scaleOut(targetScale = 0.7f))
            },
            label = "sendStopIcon",
        ) { stopping ->
            if (stopping) {
                // The usual Stop: a filled square, not an X that reads as "close".
                val stopLabel = stringResource(R.string.stop)
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .background(contentColor, androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                        .semantics { contentDescription = stopLabel },
                )
            } else {
                Icon(
                    imageVector = HugeIcons.ArrowUp02,
                    contentDescription = stringResource(R.string.send),
                    tint = contentColor,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/** How hard the model thinks: a bulb and the level ("XHigh"); a tap opens the reasoning picker. */
@Composable
internal fun ComposerReasoningChip(level: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.setting_provider_page_reasoning) + ": " + level
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.semantics { contentDescription = description },
    ) {
        Row(
            modifier = Modifier
                .height(40.dp)
                .padding(start = 12.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Idea01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = level,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** The round "+" that opens attachments, tools, search, thinking and the model. */
@Composable
internal fun ComposerPlusButton(onClick: () -> Unit) {
    // A 40dp raised disc inside a 48dp touch target.
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = CircleShape,
            color = MaterialTheme.appSurfaces.raised,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.more_options),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** Long enough to want the full-screen editor: three lines, or a paragraph that wraps that far. */
internal fun isLongDraft(text: CharSequence): Boolean =
    text.count { it == '\n' } >= 2 || text.length >= 120

/** The one-row composer: allowed (a chat with messages), nothing typed or attached, not focused, not editing. */
internal fun composerCompact(allowed: Boolean, focused: Boolean, empty: Boolean, editing: Boolean): Boolean =
    allowed && !focused && empty && !editing

/**
 * The start of a message for the edit banner: its first line, spaces collapsed, cut at a word
 * near [max] characters with an ellipsis. Null when there is no text (an image-only message).
 */
internal fun editingSnippet(text: String, max: Int = 40): String? {
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    val flat = line.split(Regex("\\s+")).joinToString(" ")
    if (flat.length <= max) return flat
    val cut = flat.take(max)
    val atWord = cut.substringBeforeLast(' ').takeIf { it.length >= max / 2 } ?: cut
    return atWord.trimEnd(',', '.', ';', ':', ' ') + "…"
}

/**
 * The composer's field and buttons. Expanded ([expanded] = 1) the field has its own line and
 * "+", the model chip, the mic and send sit under it; collapsed (0) it is one row: "+", the field,
 * the mic and send, with no chip (the header names the model). In between, everything glides
 * from one place to the other and the height follows, so the change animates without the field
 * ever leaving its place in the tree (it keeps its focus and keyboard).
 */
@Composable
private fun ComposerRows(
    expanded: () -> Float,
    plus: @Composable () -> Unit,
    chip: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    field: @Composable () -> Unit,
) {
    androidx.compose.ui.layout.Layout(
        content = {
            Box { plus() }
            Box { chip() }
            Box { field() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) { trailing() }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val t = expanded().coerceIn(0f, 1f)
        val width = constraints.maxWidth
        val gap = 4.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val plusPlaceable = measurables[0].measure(loose)
        val trailingPlaceable = measurables[3].measure(
            loose.copy(maxWidth = (width - plusPlaceable.width).coerceAtLeast(0)),
        )
        // The chip takes what "+", the mic and send leave, never the other way round.
        val chipRoom = (width - plusPlaceable.width - trailingPlaceable.width - gap * 2).coerceAtLeast(0)
        val chipPlaceable = measurables[1].measure(loose.copy(maxWidth = chipRoom))
        val compactFieldWidth = (width - plusPlaceable.width - trailingPlaceable.width).coerceAtLeast(0)
        val fieldWidth = androidx.compose.ui.util.lerp(compactFieldWidth, width, t)
        val fieldPlaceable = measurables[2].measure(
            androidx.compose.ui.unit.Constraints(
                minWidth = fieldWidth,
                maxWidth = fieldWidth,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            ),
        )
        val buttonsHeight = maxOf(plusPlaceable.height, chipPlaceable.height, trailingPlaceable.height)
        val oneRow = maxOf(fieldPlaceable.height, buttonsHeight)
        val buttonsTop = fieldPlaceable.height + gap
        val height = androidx.compose.ui.util.lerp(oneRow, buttonsTop + buttonsHeight, t)
        layout(width, height) {
            fun y(compactY: Int, expandedY: Int) = androidx.compose.ui.util.lerp(compactY, expandedY, t)
            fieldPlaceable.placeRelative(
                androidx.compose.ui.util.lerp(plusPlaceable.width, 0, t),
                y((oneRow - fieldPlaceable.height) / 2, 0),
            )
            plusPlaceable.placeRelative(
                0,
                y((oneRow - plusPlaceable.height) / 2, buttonsTop + (buttonsHeight - plusPlaceable.height) / 2),
            )
            trailingPlaceable.placeRelative(
                width - trailingPlaceable.width,
                y((oneRow - trailingPlaceable.height) / 2, buttonsTop + (buttonsHeight - trailingPlaceable.height) / 2),
            )
            // The chip fades in with the second row; folded away it is not placed (and not tappable).
            if (t > 0.01f) {
                chipPlaceable.placeRelativeWithLayer(
                    plusPlaceable.width + gap,
                    buttonsTop + (buttonsHeight - chipPlaceable.height) / 2,
                ) { alpha = t }
            }
        }
    }
}

@Composable
private fun TextInputRow(
    state: ChatInputState,
    completionProviders: List<ChatCompletionProvider>,
    onSendMessage: () -> Unit,
    loading: Boolean,
    isFullScreen: Boolean,
    onFullScreenChange: (Boolean) -> Unit,
    compactWhenIdle: Boolean,
    editingLabel: String?,
    plus: @Composable () -> Unit,
    chip: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    val settings = LocalSettings.current
    val assistant = settings.getCurrentAssistant()
    val quickMessages = remember(settings.quickMessages, assistant.quickMessageIds) {
        settings.getQuickMessagesOfAssistant(assistant)
    }

    // SOTA plan 4.2 - "/" completion over quick messages; always-on provider.
    val allCompletionProviders = remember(completionProviders, quickMessages) {
        completionProviders + QuickMessageCompletionProvider(quickMessages)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (state.isEditing()) {
            // Which message is being edited, on the soft accent: a pencil, its first words, and X.
            val surfaces = MaterialTheme.appSurfaces
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = surfaces.accentContainer,
                contentColor = surfaces.onAccentContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.PencilEdit01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = editingLabel?.let { stringResource(R.string.chat_input_editing_named, it) }
                            ?: stringResource(R.string.editing),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.cancel_edit),
                        // The only exit from edit mode was a ~24dp hit area.
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clip(CircleShape)
                            .clickable { state.clearInput() }
                            .padding(12.dp)
                            .size(18.dp),
                    )
                }
            }
        }

        var isFocused by remember { mutableStateOf(false) }
        val keyHaptics = rememberAppHaptics()
        val fieldFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(state.focusRequests) {
            if (state.focusRequests > 0) fieldFocus.requestFocus()
        }
        var completionList by remember { mutableStateOf<ChatCompletionList?>(null) }
        val receiveContentListener = rememberPasteLongTextAsFileListener(state)

        LaunchedEffect(completionProviders, isFocused) {
            if (!isFocused || completionProviders.isEmpty()) {
                completionList = null
                return@LaunchedEffect
            }

            snapshotFlow {
                ChatCompletionContext(
                    text = state.textContent.text.toString(),
                    selection = state.textContent.selection,
                )
            }.collectLatest { context ->
                val lists = completionProviders.mapNotNull { provider ->
                    try {
                        provider.complete(context)
                            ?.takeIf { it.items.isNotEmpty() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val primary = lists.firstOrNull()
                completionList = primary?.let { list ->
                    val mergedItems = lists
                        .filter { it.replacementRange == list.replacementRange }
                        .flatMap { it.items }
                        .distinctBy { it.label to it.insertText }
                        .sortedWith(
                            compareByDescending<ChatCompletionItem> { it.sortScore }
                                .thenBy { it.label.length }
                                .thenBy { it.label.lowercase() }
                        )
                        .take(8)
                    list.copy(items = mergedItems)
                }
            }
        }

        completionList?.takeIf { it.items.isNotEmpty() }?.let { list ->
            CompletionPopup(
                completionList = list,
                onItemClick = { item ->
                    state.applyCompletion(list.replacementRange, item)
                    completionList = null
                },
            )
        }

        // The field takes the full width; the buttons sit in a row under it (beside it, a long
        // draft wrapped in a narrow column between them). Idle in a running chat - empty, not
        // focused - the two rows fold into one, and a tap on the field opens them again.
        val compact = composerCompact(
            allowed = compactWhenIdle,
            focused = isFocused,
            empty = state.isEmpty(),
            editing = state.isEditing(),
        )
        val reducedMotion = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
        val expanded by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (compact) 0f else 1f,
            animationSpec = if (reducedMotion) {
                androidx.compose.animation.core.snap()
            } else {
                androidx.compose.animation.core.spring(
                    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
                    stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
                )
            },
            label = "composerExpand",
        )
        ComposerRows(
            expanded = { expanded },
            plus = plus,
            chip = chip,
            trailing = trailing,
        ) {
        TextField(
            state = state.textContent,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("chat_input")
                .contentReceiver(receiveContentListener)
                .focusRequester(fieldFocus)
                .onFocusChanged {
                    isFocused = it.isFocused
                }
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                    val action = hardwareEnterAction(
                        hardware = event.nativeKeyEvent.deviceId != android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                        shift = event.isShiftPressed,
                        ctrl = event.isCtrlPressed,
                        empty = state.isEmpty(),
                    )
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent action != EnterAction.Default
                    when (action) {
                        EnterAction.Send -> onSendMessage()
                        EnterAction.Reject -> keyHaptics.reject()
                        EnterAction.NewLine -> state.textContent.edit {
                            replace(selection.min, selection.max, "\n")
                        }
                        EnterAction.Default -> Unit
                    }
                    action != EnterAction.Default
                },
            shape = MaterialTheme.shapes.largeIncreased,
            placeholder = {
                Text(
                    text = chatInputPlaceholder(settings),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
            // Rooms: @names in the draft show in each agent's colour.
            outputTransformation = me.rerere.rikkahub.ui.components.room.rememberRoomMentionStyle(),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = if (settings.displaySetting.sendOnEnter) ImeAction.Send else ImeAction.Default
            ),
            onKeyboardAction = {
                if (settings.displaySetting.sendOnEnter && !state.isEmpty()) {
                    onSendMessage()
                }
            },
            colors = TextFieldDefaults.colors().copy(
                unfocusedIndicatorColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
            ),
            // Quick messages are offered on an empty, focused field.
            leadingIcon = if (quickMessages.isNotEmpty() && isFocused && state.isEmpty()) {
                {
                    QuickMessageButton(quickMessages = quickMessages, state = state)
                }
            } else null,
        )
        }
        if (isFullScreen) {
            FullScreenEditor(
                state = state,
                loading = loading,
                onSend = {
                    onFullScreenChange(false)
                    onSendMessage()
                },
                onDone = { onFullScreenChange(false) },
            )
        }
    }
}

// Note: keyboard clipboard-chip insertions go through commitText, which bypasses
// Compose's content receiver; only long-press Paste and Ctrl+V trigger this listener.
@Composable
private fun rememberPasteLongTextAsFileListener(state: ChatInputState): ReceiveContentListener {
    val settings = LocalSettings.current
    val filesManager: FilesManager = koinInject()
    val pasteContext = androidx.compose.ui.platform.LocalContext.current
    // File work for paste/pick runs in this scope, off the main thread.
    val attachScope = rememberCoroutineScope()
    return remember(
        settings.displaySetting.pasteLongTextAsFile, settings.displaySetting.pasteLongTextThreshold
    ) {
        ReceiveContentListener { transferableContent ->
            when {
                transferableContent.hasMediaType(MediaType.Image) -> {
                    transferableContent.consume { item ->
                        val uri = item.uri
                        // Copying a picked image into cache is disk IO; doing it
                        // in the consume callback stalled the frame and could ANR on a big photo.
                        if (uri != null) {
                            attachScope.launch {
                                try {
                                    val files = withContext(Dispatchers.IO) {
                                        filesManager.createChatFilesByContents(listOf(uri))
                                    }
                                    state.addImages(files)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    android.util.Log.w("ChatInput", "pasted image could not be attached", e)
                                    android.widget.Toast.makeText(pasteContext, R.string.chat_paste_image_failed, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        uri != null
                    }
                }

                settings.displaySetting.pasteLongTextAsFile && transferableContent.hasMediaType(MediaType.Text) -> {
                    transferableContent.consume { item ->
                        val text = item.text?.toString()
                        if (text != null && text.length > settings.displaySetting.pasteLongTextThreshold) {
                            // Writing the pasted text to a cache file is disk IO.
                            attachScope.launch {
                                val asFile = attachPastedText(
                                    text,
                                    write = { withContext(Dispatchers.IO) { filesManager.createChatTextFile(it) } },
                                    attach = { state.addFiles(listOf(it)) },
                                    fallback = { state.appendText(it) },
                                )
                                if (!asFile) {
                                    android.widget.Toast.makeText(pasteContext, R.string.chat_paste_file_failed, android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                            true
                        } else {
                            false
                        }
                    }
                }

                else -> transferableContent
            }
        }
    }
}

/**
 * Attaches a long paste as a file. The paste is taken from the clipboard event before the file is
 * written, so a write that failed lost it (and the throw crashed the app); the text now goes into
 * the input instead. True when it was attached as a file.
 */
internal suspend fun attachPastedText(
    text: String,
    write: suspend (String) -> UIMessagePart.Document,
    attach: (UIMessagePart.Document) -> Unit,
    fallback: (String) -> Unit,
): Boolean = try {
    attach(write(text))
    true
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    android.util.Log.w("ChatInput", "pasted text could not be saved as a file", e)
    fallback(text)
    false
}

@Composable
private fun CompletionPopup(
    completionList: ChatCompletionList,
    onItemClick: (ChatCompletionItem) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 0.dp,
        border = BorderStroke(Dp.Hairline, MaterialTheme.appSurfaces.cardBorder),
        color = MaterialTheme.appSurfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        ) {
            items(
                items = completionList.items,
                key = { item -> "${item.label}:${item.insertText}" },
            ) { item ->
                Surface(
                    onClick = { onItemClick(item) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // Rooms: a member shows its face in a ring of its colour.
                        val peer = item.agentId?.let { me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current?.peer(it) }
                        if (peer != null) {
                            me.rerere.rikkahub.ui.components.room.AgentFace(peer = peer, size = 24.dp)
                        } else {
                            item.icon?.let { icon ->
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (peer != null) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                                color = peer?.ink?.ink ?: androidx.compose.ui.graphics.Color.Unspecified,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            item.detail?.let { detail ->
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
}

private fun ChatInputState.applyCompletion(
    replacementRange: TextRange,
    item: ChatCompletionItem,
) {
    val textLength = textContent.text.length
    val start = replacementRange.min.coerceIn(0, textLength)
    val end = replacementRange.max.coerceIn(start, textLength)
    textContent.edit {
        replace(start, end, item.insertText)
        selection = TextRange(start + item.insertText.length)
    }
}

@Composable
private fun QuickMessageButton(
    quickMessages: List<QuickMessage>,
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(
        onClick = {
            expanded = !expanded
        }) {
        Icon(HugeIcons.Zap, stringResource(R.string.chat_input_quick_messages))
        AppDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .widthIn(min = 200.dp, max = 360.dp)
        ) {
            quickMessages.forEach { quickMessage ->
                Surface(
                    onClick = {
                        state.appendText(quickMessage.content)
                        expanded = false
                    },
                    color = Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp)
                    ) {
                        Text(
                            text = quickMessage.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = quickMessage.content,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenEditor(
    state: ChatInputState,
    loading: Boolean,
    onSend: () -> Unit,
    onDone: () -> Unit,
) {
    BasicAlertDialog(
        onDismissRequest = {
            onDone()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // Phase 10 R9c: safeDrawingPadding already includes the IME inset; the
                // extra imePadding double-compensated the keyboard in this full-screen
                // editor.
                .safeDrawingPadding(),
            verticalArrangement = Arrangement.Bottom
        ) {
            // It rises like a sheet.
            val shown = remember { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
            AnimatedVisibility(
                visibleState = shown,
                enter = androidx.compose.animation.slideInVertically(tween(280)) { it / 4 } + fadeIn(tween(200)),
            ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                color = MaterialTheme.appSurfaces.card,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = MaterialTheme.shapes.extraLarge.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp))
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onDone) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.chat_input_close_editor))
                        }
                        val counts by remember(state) { derivedStateOf { draftCounts(state.textContent.text) } }
                        Text(
                            text = pluralStringResource(R.plurals.chat_input_words, counts.first, counts.first) + " · " +
                                pluralStringResource(R.plurals.chat_input_chars, counts.second, counts.second),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        SendButton(
                            loading = false,
                            empty = state.isEmpty(),
                            onClick = onSend,
                            onLongClick = {},
                        )
                    }
                    if (state.messageContent.isNotEmpty()) {
                        MediaFileInputRow(state = state)
                    }
                    val receiveContentListener = rememberPasteLongTextAsFileListener(state)
                    // Opens ready to type: the keyboard used to need a second tap.
                    val editorFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                    LaunchedEffect(Unit) { runCatching { editorFocus.requestFocus() } }
                    TextField(
                        state = state.textContent,
                        modifier = Modifier
                            .padding(bottom = 2.dp)
                            .fillMaxSize()
                            .focusRequester(editorFocus)
                            .contentReceiver(receiveContentListener),
                        shape = MaterialTheme.shapes.extraLarge,
                        placeholder = {
                            Text(chatInputPlaceholder(LocalSettings.current))
                        },
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                        ),
                        colors = TextFieldDefaults.colors().copy(
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                    )
                }
            }
            }
        }
    }
}

/** Words and characters in a draft, for the full-screen editor's header. */
internal fun draftCounts(text: CharSequence): Pair<Int, Int> {
    val s = text.toString()
    val words = s.split(Regex("\\s+")).count { it.isNotEmpty() }
    return words to s.codePointCount(0, s.length)
}

/** What a press of Enter does in the composer. */
internal enum class EnterAction { Send, NewLine, Reject, Default }

/**
 * Enter on a hardware keyboard sends (a gentle no on an empty draft); Shift or Ctrl with it
 * makes a new line. The on-screen keyboard keeps its own Enter behaviour.
 */
internal fun hardwareEnterAction(hardware: Boolean, shift: Boolean, ctrl: Boolean, empty: Boolean): EnterAction = when {
    !hardware -> EnterAction.Default
    shift || ctrl -> EnterAction.NewLine
    empty -> EnterAction.Reject
    else -> EnterAction.Send
}

private const val VOICE_HINT_SHOWN_KEY = "composer_voice_hint_shown"

/** "Reply to Marianne" - names who answers; the generic hint is the fallback. In a room: "Message the room". */
@Composable
private fun chatInputPlaceholder(settings: Settings): String {
    if (me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current != null) {
        return stringResource(R.string.room_message_placeholder)
    }
    val name = settings.getCurrentAssistant().name
    return if (name.isBlank()) {
        stringResource(R.string.chat_input_placeholder)
    } else {
        stringResource(R.string.chat_input_placeholder_named, name)
    }
}

/**
 * The composer's send controls. During a reply the round button is Stop; when text is typed a
 * separate arrow beside it queues the text to send after the reply, so typing a follow-up never
 * stops the reply by accident.
 */
@Composable
internal fun ComposerSendControls(
    loading: Boolean,
    empty: Boolean,
    onPrimary: () -> Unit,
    onQueue: () -> Unit,
    onLongClick: () -> Unit,
    /** E1 - tap sends the text into the running task; long-press keeps it for after the reply. */
    onSteer: (() -> Unit)? = null,
    /** An edit is open: the arrow sends it (the reply running stops first). */
    editing: Boolean = false,
    /** The round button's taps and last send, shared with the keyboard's Send. */
    taps: SendTaps = remember { SendTaps() },
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(
            visible = loading && !empty,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
        ) {
            val haptics = rememberAppHaptics()
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .requiredSize(48.dp)
                    .clip(CircleShape)
                    .combinedClickable(
                        onClick = {
                            haptics.confirm()
                            if (onSteer != null) onSteer() else onQueue()
                        },
                        onLongClick = if (onSteer != null) {
                            {
                                haptics.confirm()
                                onQueue()
                            }
                        } else {
                            null
                        },
                    ),
            ) {
                Surface(modifier = Modifier.size(40.dp), shape = CircleShape, color = MaterialTheme.colorScheme.primary) {}
                Icon(
                    imageVector = HugeIcons.ArrowUp02,
                    contentDescription = stringResource(
                        when {
                            editing -> R.string.chat_send_edit
                            onSteer != null -> R.string.chat_steer_now
                            else -> R.string.chat_send_after_reply
                        },
                    ),
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        SendButton(
            loading = loading,
            empty = empty,
            onClick = onPrimary,
            onLongClick = onLongClick,
            taps = taps,
        )
    }
}

/** How long Stop ignores taps after a send: a double tap on Send must not stop the reply it started. */
internal const val STOP_AFTER_SEND_GUARD_MS = 400L

internal enum class PrimaryTap { SEND, STOP, IGNORE }

/**
 * What a tap on the round send/stop button does. While a reply runs it is Stop, except right after
 * this composer sent: the next frame already draws Stop, and the second tap of a double tap (or a
 * tap again because nothing seemed to happen) cancelled the turn the first one started.
 */
internal fun primaryTapAction(loading: Boolean, msSinceSend: Long): PrimaryTap = when {
    !loading -> PrimaryTap.SEND
    msSinceSend in 0 until STOP_AFTER_SEND_GUARD_MS -> PrimaryTap.IGNORE
    else -> PrimaryTap.STOP
}

/**
 * A tap counts only as what the button showed when the finger went down: one that went down on
 * Send and lifted after the reply started (the button turned into Stop under it) is not a Stop,
 * nor the reverse. [stopAtDown] is null for a tap without a touch (an accessibility click).
 */
internal fun tapLandsAsDrawn(stopAtDown: Boolean?, stopNow: Boolean): Boolean =
    stopAtDown == null || stopAtDown == stopNow

/**
 * What the round button keeps between taps: its face and the time at the last touch-down, and the
 * last Send, its own or the keyboard's (uptime, as a touch is timed).
 */
internal class SendTaps {
    var stopAtDown: Boolean? = null
    var downAt = -1L
    var sentAt = -1L

    /**
     * The keyboard's Send (or Enter, the queue arrow, the full-screen editor's Send). One that starts
     * a reply ([loading] false) turns the button into Stop under a finger that may be on its way to
     * it, so a tap within STOP_AFTER_SEND_GUARD_MS is dropped as for the button's own Send. One sent
     * while a reply runs changes nothing under the finger: a Stop then is meant, and stops.
     */
    fun keyboardSend(loading: Boolean, at: Long = android.os.SystemClock.uptimeMillis()) {
        if (!loading) sentAt = at
    }
}

/**
 * One tap on the round button, by what it showed when the finger went down and when ([downAt],
 * [sentAt]: touch-down times; -1 when unknown, e.g. an accessibility click). A tap that went down
 * on the other face is dropped, and so is a Stop within [STOP_AFTER_SEND_GUARD_MS] of this
 * button's own Send (the second tap of a double tap stopped the reply the first one started).
 */
internal fun sendButtonTap(stopAtDown: Boolean?, stopNow: Boolean, downAt: Long, sentAt: Long): PrimaryTap {
    if (!tapLandsAsDrawn(stopAtDown, stopNow)) return PrimaryTap.IGNORE
    val sinceSend = if (downAt >= 0 && sentAt >= 0) downAt - sentAt else Long.MAX_VALUE
    return primaryTapAction(loading = stopNow, msSinceSend = sinceSend)
}

/** What the arrow beside Stop does while a reply runs. */
internal enum class ComposerArrow { SEND_EDIT, SEND, STEER }

/**
 * An open edit is sent (the service stops the running reply before changing the chat); it used
 * to do nothing at all. A room never steers, it sends; a 1:1 chat steers the running task.
 */
internal fun composerArrowAction(editing: Boolean, room: Boolean): ComposerArrow = when {
    editing -> ComposerArrow.SEND_EDIT
    room -> ComposerArrow.SEND
    else -> ComposerArrow.STEER
}

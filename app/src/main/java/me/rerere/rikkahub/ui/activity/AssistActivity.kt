package me.rerere.rikkahub.ui.activity
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.draw.drawWithContent

import androidx.compose.foundation.horizontalScroll
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.EyeOff
import me.rerere.hugeicons.stroke.VolumeOff
import me.rerere.hugeicons.stroke.TextCreation
import me.rerere.hugeicons.stroke.LinkSquare02
import me.rerere.hugeicons.stroke.Copy01
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.assist.AssistContext
import me.rerere.rikkahub.assist.AssistContextHolder
import me.rerere.rikkahub.assist.buildAssistParts
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.visibleErrorsFor
import me.rerere.rikkahub.ui.components.ai.AsrButton
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.AxonTheme
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import kotlin.math.roundToInt
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.SquareLock02
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.assist.AssistBubble
import me.rerere.rikkahub.assist.AssistLauncher
import me.rerere.rikkahub.assist.AssistThread
import me.rerere.rikkahub.assist.AssistUiPrefs
import me.rerere.rikkahub.assist.RikkaAssistSession
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.pages.setting.AxonMark

private const val TAG = "AxonAssist"

/**
 * A1 (SOTA round) - the assist panel. Started by [me.rerere.rikkahub.assist.RikkaAssistSession]
 * through startAssistantActivity; translucent, excluded from recents, isolated task.
 *
 * It shows what was captured from the screen, sends an instruction + the screen context
 * through the normal ChatService pipeline (full tool access, BYO-key models), streams the
 * answer back, and hands off to the full chat when the user wants to continue there.
 */
class AssistActivity : ComponentActivity() {
    /**
     * Whether the panel was opened over the lock screen. Read again whenever the panel is brought
     * back (onNewIntent, onResume): computed once at creation, it went stale when the same panel was
     * re-launched after the device locked or unlocked.
     */
    private var fromKeyguard by androidx.compose.runtime.mutableStateOf(false)

    private fun readFromKeyguard(): Boolean {
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        return intent?.getBooleanExtra(EXTRA_FROM_KEYGUARD, false) == true ||
            keyguardManager?.let { it.isKeyguardLocked || it.isDeviceLocked } == true
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        fromKeyguard = readFromKeyguard()
    }

    override fun onResume() {
        super.onResume()
        fromKeyguard = readFromKeyguard()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Full-protocol round - the platform keyguard assist callback
        // (RikkaAssistService.onLaunchVoiceAssistFromKeyguard) requires a window that
        // shows over the keyguard; harmless when the panel is invoked unlocked.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        // Follow-up (found on-device) - panels launched from the lock screen must never
        // surface captures of the last foreground app (see RikkaAssistService). One UI
        // can also deliver the invocation through the SESSION path with no service extra
        // (its own panel start), so ask the platform directly as well: while this panel
        // occludes the keyguard the device is still locked, and captures taken in that
        // state can contain the last foreground window (launcher or app).
        fromKeyguard = readFromKeyguard()
        // The "block screenshots and recents previews" toggle
        // (secureWindow) only covered RouteActivity; the assist overlay renders
        // conversation content and captured screen text and can stay visible over the
        // keyguard, so it must honor the same flag.
        lifecycleScope.launch {
            val secure = runCatching {
                org.koin.java.KoinJavaComponent.getKoin()
                    .get<me.rerere.rikkahub.data.datastore.SettingsStore>()
                    .settingsFlowRaw.first().displaySetting.secureWindow
            }.getOrDefault(false)
            if (secure) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        // Full-screen and edge to edge: the bar places itself and keeps clear of the
        // system bars and the keyboard through insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AxonTheme {
                val assistContext by AssistContextHolder.latest.collectAsStateWithLifecycle()
                // The answer renders through MarkdownBlock, which reads LocalSettings; this
                // activity is outside RouteActivity's provider, so it supplies its own.
                val settingsStore: SettingsStore = koinInject()
                val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalSettings provides settings) {
                    me.rerere.rikkahub.ui.context.OverlayChatLocals {
                    // The panel reaches the chat database: wait for a staged restore or the
                    // pre-update copy to finish instead of opening it on the main thread.
                    me.rerere.rikkahub.ui.components.RestoreGate {
                    AssistPanel(
                        assistContextRaw = assistContext,
                        fromKeyguard = fromKeyguard,
                        startListening = launchedByVoice(intent),
                        onClose = { finish() },
                        onOpenChat = { conversationId ->
                            startActivity(
                                Intent(this, RouteActivity::class.java)
                                    .putExtra("conversationId", conversationId)
                            )
                            finish()
                        },
                    )
                    }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        AssistContextHolder.reset()
        // End the system session too, so the bubble's next tap starts a fresh one (a
        // still-shown session would ignore the new show and never open the bar).
        RikkaAssistSession.hideCurrent()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AxonAssist"

        /** Follow-up - true when the panel was launched from the lock screen. */
        const val EXTRA_FROM_KEYGUARD = "me.rerere.rikkahub.assist.EXTRA_FROM_KEYGUARD"
    }
}

/**
 * True when a send from the assist panel would run with the
 * device still locked. The panel's tool surface reads SMS / contacts / files, so the
 * unlock prompt has to precede it (capture suppression alone left the tools reachable
 * with one tap). Keyed off the LIVE keyguard state: the old launch-time `fromKeyguard`
 * conjunct left a panel opened while unlocked (and left on screen when the device locks)
 * fully interactive over the keyguard with no gate.
 */
internal val AXON_CLAY = Color(0xFFD97757)
internal val AXON_CREAM = Color(0xFFFAF6EE)
internal val ASSIST_GRAPHITE = Color(0xFF1E1D1A)
internal val ASSIST_GRAPHITE_RAISED = Color(0xFF2B2A26)

internal fun requiresUnlockForAssistSend(
    isKeyguardLocked: Boolean,
    isDeviceLocked: Boolean,
): Boolean = isKeyguardLocked || isDeviceLocked

@Composable
private fun AssistPanel(
    assistContextRaw: AssistContext?,
    fromKeyguard: Boolean,
    /** P9c - opened by voice: listen at once instead of raising the keyboard. */
    startListening: Boolean = false,
    onClose: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    // Follow-up (found on-device) - on a locked screen the platform capture can still
    // contain the last foreground app: the occluding panel hides the keyguard, and
    // windows behind it render normally, so the assist capture grabs them. Nothing
    // captured while locked may be displayed, sent, or left in the holder; the opaque
    // backdrop below also stops the locked content being read THROUGH the panel.
    val assistContext: AssistContext? = if (fromKeyguard) null else assistContextRaw
    if (fromKeyguard) {
        LaunchedEffect(Unit) { AssistContextHolder.reset() }
    }
    val context = LocalContext.current
    val chatService: ChatService = koinInject()
    // Outlives the panel: Insert closes it first, then types into the app below.
    val appScope: me.rerere.rikkahub.AppScope = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val filesManager: FilesManager = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // Reopened from the bubble: carry on with the bubble's conversation.
    var conversationId by rememberSaveable { mutableStateOf<String?>(AssistThread.takeForOpen()) }
    var initializedId by remember { mutableStateOf<String?>(null) }
    var input by rememberSaveable { mutableStateOf("") }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    // Voice in: the same multi-provider ASR stack the chat input uses.
    val asr = rememberCustomAsrState()
    val asrSnapshot by asr.state.collectAsStateWithLifecycle()
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permissionState = asrPermission)
    var asrBase by remember { mutableStateOf("") }

    fun toggleMic() {
        when (asrSnapshot.status) {
            ASRStatus.Listening -> asr.stop()
            ASRStatus.Idle, ASRStatus.Error -> {
                if (!asrPermission.allRequiredPermissionsGranted) {
                    asrPermission.requestPermissions()
                } else {
                    asrBase = input
                    asr.start { transcript ->
                        val spacer = if (asrBase.isBlank() || transcript.isBlank()) "" else " "
                        input = asrBase + spacer + transcript
                    }
                }
            }
            ASRStatus.Connecting, ASRStatus.Stopping -> {}
        }
    }

    // Voice out: opt-in per panel, speaks each finished answer once.
    val tts = rememberCustomTtsState()
    val isSpeaking by tts.isSpeaking.collectAsStateWithLifecycle()
    var speakOverride by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var lastSpoken by remember { mutableStateOf("") }
    val speakEnabled = speakOverride ?: settings.assistVoiceReply

    // Live view of the assist conversation: answers stream in as the model generates.
    // The panel holds the chat's session while it shows it: without a reference the session
    // was dropped 5 s after a turn ended, and the panel kept watching the dead one (an Allow
    // tapped later resumed in a new session the panel never saw).
    val heldConversation = parseAssistConversationId(conversationId)
    androidx.compose.runtime.DisposableEffect(heldConversation) {
        heldConversation?.let(chatService::addConversationReference)
        onDispose { heldConversation?.let(chatService::removeConversationReference) }
    }
    val conversation by produceState<Conversation?>(initialValue = null, key1 = conversationId) {
        val id = conversationId
        if (id == null) {
            value = null
            return@produceState
        }
        runCatching { chatService.getConversationFlow(Uuid.parse(id)) }
            .getOrNull()
            ?.collect { value = it }
    }
    val processingStatus by produceState<String?>(initialValue = null, key1 = conversationId) {
        val id = conversationId
        if (id == null) {
            value = null
            return@produceState
        }
        runCatching { chatService.getProcessingStatusFlow(Uuid.parse(id)) }
            .getOrNull()
            ?.collect { value = it }
    }

    // Full-protocol round - the panel previously swallowed every failure: a failed send
    // showed nothing at all (no error surface, unlike the main chat), and a paused queue
    // blocked later sends with no way to resume. Surface both.
    val allErrors by chatService.errors.collectAsStateWithLifecycle()
    val queueState by produceState<MessageQueueState?>(initialValue = null, key1 = conversationId) {
        val id = conversationId
        if (id == null) {
            value = null
            return@produceState
        }
        runCatching { chatService.getMessageQueueFlow(Uuid.parse(id)) }
            .getOrNull()
            ?.collect { value = it }
    }

    val lastAssistant = conversation?.messageNodes
        ?.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.currentMessage
    val answerText = lastAssistant?.toText()?.trim().orEmpty()
    val answerFinished = lastAssistant?.finishedAt != null
    // A call waiting for the owner's yes is answered here, not by going to the app.
    val pendingTool = lastAssistant?.parts
        ?.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Tool>()
        ?.firstOrNull { it.isPending }
    val generating by produceState(initialValue = false, key1 = conversationId) {
        val id = parseAssistConversationId(conversationId)
        if (id == null) {
            value = false
            return@produceState
        }
        chatService.getGenerationJobStateFlow(id).collect { value = it != null }
    }
    // The answer is written in at a steady pace while it streams.
    val pacedAnswer = me.rerere.rikkahub.ui.components.message.rememberPacedText(answerText, streaming = generating).text
    val answerBody = remember { androidx.compose.runtime.movableContentOf { text: String ->
        MarkdownBlock(content = text, style = MaterialTheme.typography.bodyMedium)
    } }

    val convUuid = parseAssistConversationId(conversationId)
    val visibleError = convUuid?.let { visibleErrorsFor(allErrors, it).lastOrNull() }
    val queuePaused = queueState?.paused == true

    val instructionSummarize = stringResource(R.string.assist_instruction_summarize)
    val instructionExplain = stringResource(R.string.assist_instruction_explain)
    val instructionTranslate = stringResource(R.string.assist_instruction_translate)
    val instructionReply = stringResource(R.string.assist_instruction_reply)

    fun send(instruction: String) {
        val text = instruction.trim()
        if (text.isBlank()) return
        // P9c - "stop" / "pause" said while the agent works on the phone pauses it, hands-free.
        if (isPauseUtterance(text) && me.rerere.rikkahub.service.AgentOverlay.isWorking) {
            me.rerere.rikkahub.data.ai.tools.local.AgentPause.pause(me.rerere.rikkahub.data.ai.tools.local.AgentPause.OWNER_BUTTON)
            android.widget.Toast.makeText(context, R.string.assist_agent_paused, android.widget.Toast.LENGTH_SHORT).show()
            onClose()
            return
        }
        // On a locked device the panel must not run the full
        // tool surface: SMS/contacts/files reads were one approval-tap away with no PIN.
        // The gate keys off the LIVE keyguard state, not the launch-time fromKeyguard
        // snapshot (C25 only covered launches that already happened behind the keyguard;
        // a panel opened unlocked and left on screen when the device locks stayed fully
        // interactive with no gate). The re-entrant call proceeds once the keyguard is
        // dismissed.
        val activity = context as? android.app.Activity
        val km = activity?.getSystemService(KeyguardManager::class.java)
        if (activity != null && km != null &&
            requiresUnlockForAssistSend(km.isKeyguardLocked, km.isDeviceLocked)
        ) {
            km.requestDismissKeyguard(
                activity,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        send(instruction)
                    }
                },
            )
            return
        }
        input = ""
        // On the app's scope, not the panel's: closing the panel while the screenshot is still
        // being saved cancelled the send, and the question was lost.
        appScope.launch {
            val id = conversationId ?: Uuid.random().toString().also { conversationId = it }
            AssistThread.touch(id)
            val uuid = Uuid.parse(id)
            // Seed the assistant's preset messages / hydrate the session exactly like the
            // main chat does on first open; without this the panel's conversations lacked
            // the presets every other entry point shares (and a restored panel could show
            // an empty conversation). initializeConversation is idempotent; run it once per
            // id so a second send during streaming can never replace the live session.
            if (initializedId != id) {
                initializedId = id
                runCatching { chatService.initializeConversation(uuid) }
                    .onFailure { Log.w(TAG, "assist initializeConversation failed", it) }
            }
            val screenshotUri = if (settings.assistIncludeScreenshot) {
                withContext(Dispatchers.IO) {
                    compressScreenshot(assistContext?.screenshot)?.let { bytes ->
                        runCatching {
                            filesManager.createChatFilesByByteArrays(
                                byteArrays = listOf(bytes),
                                displayName = "assist_screen.jpg",
                                mimeType = "image/jpeg",
                            ).firstOrNull()?.toString()
                        }.onFailure {
                            Log.w(TAG, "assist screenshot persist failed", it)
                        }.getOrNull()
                    }
                }
            } else {
                null
            }
            chatService.sendMessage(
                conversationId = uuid,
                content = buildAssistParts(
                    instruction = text,
                    context = assistContext,
                    includeText = settings.assistIncludeScreenText,
                    screenshotUri = screenshotUri,
                ),
                ownerTyped = true,
            )
        }
    }

    var barFraction by remember { mutableFloatStateOf(AssistUiPrefs.barFraction(context)) }
    var panelHeight by remember { mutableIntStateOf(0) }
    var askOverlayPermission by remember { mutableStateOf(false) }
    val panelTitle = stringResource(R.string.assist_panel_title)

    // Tapping outside the bar (or its logo) shrinks it to the bubble; without the overlay
    // permission the bar asks for it once instead. On the lock screen there is no bubble.
    fun shrink() {
        when {
            fromKeyguard -> onClose()
            AssistBubble.canShow(context) -> {
                AssistBubble.show(context)
                onClose()
            }
            else -> askOverlayPermission = true
        }
    }

    fun unlockAndReopen() {
        val activity = context as? android.app.Activity ?: return
        activity.getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(
            activity,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    // A fresh invocation, so the screen behind is read now that it may be.
                    onClose()
                    AssistLauncher.open(context.applicationContext, continueThread = true)
                }
            },
        )
    }

    // The orb says what the panel is doing: listening, working, waiting for the owner, at rest.
    val orbState = when {
        asrSnapshot.status == ASRStatus.Listening -> me.rerere.rikkahub.ui.overlay.OrbState.LISTENING
        pendingTool != null -> me.rerere.rikkahub.ui.overlay.OrbState.NEEDS_YOU
        generating || processingStatus != null -> me.rerere.rikkahub.ui.overlay.OrbState.WORKING
        else -> me.rerere.rikkahub.ui.overlay.OrbState.IDLE
    }
    // The panel rises into place once, when it opens.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enter by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = androidx.compose.animation.core.tween(
            durationMillis = 260,
            easing = androidx.compose.animation.core.FastOutSlowInEasing,
        ),
        label = "assist-enter",
    )
    // Dims the app behind towards the edge the bar sits at, so the panel reads on any screen.
    val scrimAtBottom = barFraction > 0.5f
    val scrim = if (fromKeyguard) {
        androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.background)
    } else {
        val edge = Color.Black.copy(alpha = 0.55f * enter)
        val mid = Color.Black.copy(alpha = 0.14f * enter)
        androidx.compose.ui.graphics.Brush.verticalGradient(
            colorStops = if (scrimAtBottom) {
                arrayOf(0f to Color.Transparent, 0.45f to mid, 1f to edge)
            } else {
                arrayOf(0f to edge, 0.55f to mid, 1f to Color.Transparent)
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(scrim)
            .pointerInput(Unit) { detectTapGestures { shrink() } }
            .systemBarsPadding()
            .imePadding()
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val free = (constraints.maxHeight - panelHeight).coerceAtLeast(0)
            val answerMax = with(LocalDensity.current) { (constraints.maxHeight * 0.5f).toDp() }
            // The answer grows away from the screen edge the bar is parked at.
            val answerAbove = barFraction > 0.5f
            val ctx = assistContext
            val hasScreen = ctx != null && (ctx.screenTexts.isNotEmpty() || ctx.screenshot != null)
            val showAnswerCard = showPreview || processingStatus != null || queuePaused ||
                visibleError != null || answerText.isNotEmpty() || pendingTool != null || generating

            val dock: @Composable () -> Unit = {
                AssistDock(
                    seeing = when {
                        fromKeyguard -> stringResource(R.string.assist_locked_note)
                        hasScreen && ctx != null -> stringResource(
                            R.string.assist_panel_captured_app,
                            ctx.appLabel ?: ctx.packageName ?: "?",
                        )
                        else -> stringResource(R.string.assist_panel_no_context)
                    },
                    seeingIcon = when {
                        fromKeyguard -> HugeIcons.SquareLock02
                        showPreview -> HugeIcons.EyeOff
                        else -> HugeIcons.Eye
                    },
                    seeingLabel = stringResource(
                        when {
                            fromKeyguard -> R.string.assist_unlock
                            showPreview -> R.string.assist_hide_context
                            else -> R.string.assist_view_context
                        },
                    ),
                    onSeeing = if (fromKeyguard || hasScreen) {
                        { if (fromKeyguard) unlockAndReopen() else showPreview = !showPreview }
                    } else {
                        null
                    },
                    speakEnabled = speakEnabled,
                    speakLabel = stringResource(if (isSpeaking) R.string.assist_stop_speaking else R.string.assist_speak),
                    onSpeak = { if (isSpeaking) tts.stop() else speakOverride = !speakEnabled },
                    suggestions = if (hasScreen && !fromKeyguard) {
                        listOf(
                            stringResource(R.string.assist_chip_summarize) to { send(instructionSummarize) },
                            stringResource(R.string.assist_chip_explain) to { send(instructionExplain) },
                            stringResource(R.string.assist_chip_translate) to { send(instructionTranslate) },
                            stringResource(R.string.assist_chip_reply) to { send(instructionReply) },
                        )
                    } else {
                        emptyList()
                    },
                    orbState = orbState,
                    onHandleDrag = { delta ->
                        if (free > 0) barFraction = (barFraction + delta / free).coerceIn(0f, 1f)
                    },
                    onHandleDragStopped = { AssistUiPrefs.setBarFraction(context, barFraction) },
                    onHandleTap = { shrink() },
                    input = input,
                    onInput = { input = it },
                    hint = stringResource(if (hasScreen) R.string.assist_input_hint else R.string.assist_hint_anything),
                    focusRequester = focusRequester,
                    mic = { AsrButton(state = asrSnapshot, onClick = { toggleMic() }) },
                    onSend = { send(input) },
                )
            }

            val permissionCard: @Composable () -> Unit = {
                AssistSurface(shape = RoundedCornerShape(24.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.assist_overlay_needed), style = MaterialTheme.typography.bodyMedium)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            AppQuietButton(onClick = onClose) { Text(stringResource(R.string.assist_panel_close)) }
                            AppPrimaryButton(onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            "package:${context.packageName}".toUri(),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }.onFailure { Log.w(TAG, "overlay permission screen failed", it) }
                                onClose()
                            }) { Text(stringResource(R.string.assist_overlay_allow)) }
                        }
                    }
                }
            }

            val answerCard: @Composable () -> Unit = {
                AssistSurface(shape = RoundedCornerShape(24.dp)) {
                    Column(
                        modifier = Modifier
                            .animateContentSize()
                            .padding(start = 16.dp, end = 10.dp, top = 14.dp, bottom = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (showPreview && ctx != null) {
                            ctx.screenshot?.let { bmp ->
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = stringResource(R.string.assist_screenshot_alt),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 180.dp)
                                        .clip(RoundedCornerShape(14.dp)),
                                    contentScale = ContentScale.Fit,
                                )
                            }
                            if (ctx.screenTexts.isNotEmpty()) {
                                Surface(color = assistField(), shape = RoundedCornerShape(14.dp)) {
                                    Text(
                                        text = ctx.screenTexts.joinToString("\n"),
                                        modifier = Modifier
                                            .padding(10.dp)
                                            .heightIn(max = 160.dp)
                                            .verticalScroll(rememberScrollState()),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        processingStatus?.let { status ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                me.rerere.rikkahub.ui.overlay.AxonOrb(
                                    state = me.rerere.rikkahub.ui.overlay.OrbState.WORKING,
                                    size = 18.dp,
                                )
                                Text(text = status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }

                        if (queuePaused) {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(R.string.chat_page_voice_resume_queue),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                AppQuietButton(onClick = { convUuid?.let { chatService.resumeMessageQueue(it) } }) {
                                    Text(stringResource(R.string.chat_page_queue_resume))
                                }
                            }
                        }

                        visibleError?.let { error ->
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(
                                        text = error.title ?: error.error.message ?: stringResource(R.string.assist_error_generic),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier
                                            .heightIn(max = 120.dp)
                                            .verticalScroll(rememberScrollState()),
                                    )
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        AppQuietButton(
                                            onClick = { chatService.dismissError(error.id) },
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                        ) {
                                            Text(stringResource(R.string.chat_page_dismiss_error))
                                        }
                                    }
                                }
                            }
                        }

                        if (answerText.isNotEmpty()) {
                            val answerScroll = rememberScrollState()
                            // Stays on the newest words while the answer is written, including the
                            // last words the pacer reveals after the stream ends.
                            val writing by androidx.compose.runtime.rememberUpdatedState(
                                generating || pacedAnswer.length < answerText.length,
                            )
                            LaunchedEffect(answerScroll) {
                                androidx.compose.runtime.snapshotFlow { answerScroll.maxValue }
                                    .collect { if (writing) answerScroll.scrollTo(it) }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = 6.dp)
                                    .heightIn(max = answerMax)
                                    .verticalScroll(answerScroll),
                            ) {
                                // Selectable once written; the same rendered text moves in.
                                if (answerFinished && !generating) {
                                    androidx.compose.foundation.text.selection.SelectionContainer { answerBody(pacedAnswer) }
                                } else {
                                    answerBody(pacedAnswer)
                                }
                            }
                        }

                        pendingTool?.takeIf { it.toolName in ASSIST_CHAT_ONLY_TOOLS }?.let {
                            // A question or a job to set up needs the full chat card.
                            val openId = conversationId
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(R.string.assist_answer_in_chat),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                if (openId != null) {
                                    AppQuietButton(onClick = { onOpenChat(openId) }) {
                                        Text(stringResource(R.string.assist_open_in_chat))
                                    }
                                }
                            }
                        }
                        pendingTool?.takeIf { it.toolName !in ASSIST_CHAT_ONLY_TOOLS }?.let { tool -> androidx.compose.runtime.key(tool.toolCallId) {
                            var inFlight by remember(tool.toolCallId) { mutableStateOf(false) }
                            val review = remember(tool) { me.rerere.rikkahub.data.ai.tools.ShellRisk.cardReview(tool) }
                            me.rerere.rikkahub.ui.components.message.ToolApprovalCard(
                                title = stringResource(
                                    R.string.tool_approval_run,
                                    me.rerere.rikkahub.ui.components.message.tools.humanToolName(tool.toolName),
                                ),
                                // What will run, so nothing is approved blind from an overlay.
                                detail = assistApprovalDetail(tool.input),
                                notes = {
                                    if (review?.flags?.isNotEmpty() == true) {
                                        Text(
                                            text = review.flags.joinToString(" · ") { it.wire.replace('_', ' ') },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                },
                                allowAlways = false,
                                enabled = !inFlight,
                                onAllow = {
                                    inFlight = true
                                    convUuid?.let {
                                        chatService.handleToolApproval(it, tool.toolCallId, approved = true, toolName = tool.toolName)
                                    }
                                },
                                onAllowChat = {},
                                onAlways = {},
                                onDeny = {
                                    inFlight = true
                                    convUuid?.let {
                                        chatService.handleToolApproval(it, tool.toolCallId, approved = false, toolName = tool.toolName)
                                    }
                                },
                                // Once only here: grants are given in the app, where the full card is.
                                allowChat = false,
                                holdToAllow = review?.flags?.isNotEmpty() == true ||
                                    me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.results[tool.toolCallId]?.match ==
                                    me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Match.NO,
                            )
                        } }

                        val openId = conversationId
                        if (openId != null) {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                if (generating) {
                                    // Stop while it writes.
                                    val stopLabel = stringResource(R.string.stop)
                                    IconButton(onClick = { convUuid?.let { id -> scope.launch { chatService.stopGeneration(id) } } }) {
                                        Box(
                                            modifier = Modifier
                                                .size(12.dp)
                                                .clip(RoundedCornerShape(3.dp))
                                                .background(MaterialTheme.colorScheme.onSurface)
                                                .semantics { contentDescription = stopLabel },
                                        )
                                    }
                                } else if (answerText.isNotEmpty()) {
                                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                                    AssistAction(HugeIcons.Copy01, stringResource(R.string.copy)) {
                                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(answerText))
                                    }
                                    // Types the answer into the text field of the app behind the panel.
                                    if (!fromKeyguard) {
                                        AssistAction(HugeIcons.TextCreation, stringResource(R.string.assist_insert)) {
                                            val text = answerText
                                            val app = context.applicationContext
                                            onClose()
                                            appScope.launch {
                                                kotlinx.coroutines.delay(ASSIST_INSERT_SETTLE_MS)
                                                insertIntoFocusedField(app, text)
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = {
                                    tts.stop()
                                    conversationId = null
                                    lastSpoken = ""
                                    AssistThread.clear()
                                }) {
                                    Icon(
                                        HugeIcons.Add01,
                                        contentDescription = stringResource(R.string.assist_new_question),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (answerText.isNotEmpty()) {
                                    AssistAction(HugeIcons.LinkSquare02, stringResource(R.string.assist_open_in_chat)) {
                                        onOpenChat(openId)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(0, (free * barFraction).roundToInt()) }
                    .graphicsLayer {
                        alpha = enter
                        translationY = (1f - enter) * 28.dp.toPx() * (if (answerAbove) 1f else -1f)
                    }
                    .onSizeChanged { panelHeight = it.height }
                    // Taps on the panel itself never fall through to the shrink-on-tap backdrop.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .semantics { paneTitle = panelTitle },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val answerVisible: @Composable () -> Unit = {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showAnswerCard,
                        enter = androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(),
                        exit = androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut(),
                    ) { answerCard() }
                }
                if (answerAbove) {
                    answerVisible()
                    if (askOverlayPermission) permissionCard()
                    dock()
                } else {
                    dock()
                    if (askOverlayPermission) permissionCard()
                    answerVisible()
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        // P9c - a voice launch listens at once; a typed launch focuses the field.
        if (startListening) toggleMic() else focusRequester.requestFocus()
    }

    // Speak each finished answer exactly once while the toggle is on.
    LaunchedEffect(answerText, answerFinished, speakEnabled) {
        if (speakEnabled && answerFinished && answerText.isNotEmpty() && answerText != lastSpoken) {
            lastSpoken = answerText
            tts.speak(answerText)
        }
    }
}


/**
 * The bar of the floating assistant: what Axon is looking at (tap to see it) with the voice-out
 * switch, one sideways row of things to ask about the screen, and the ask box, whose orb is
 * the bar's handle. Plain inputs, so it can be drawn on its own.
 */
@Composable
internal fun AssistDock(
    seeing: String,
    seeingIcon: androidx.compose.ui.graphics.vector.ImageVector,
    seeingLabel: String,
    onSeeing: (() -> Unit)?,
    speakEnabled: Boolean,
    speakLabel: String,
    onSpeak: () -> Unit,
    suggestions: List<Pair<String, () -> Unit>>,
    orbState: me.rerere.rikkahub.ui.overlay.OrbState,
    /** The orb is the bar's handle: drag to move the bar, tap to shrink it. */
    onHandleDrag: (Float) -> Unit,
    onHandleDragStopped: () -> Unit,
    onHandleTap: () -> Unit,
    input: String,
    onInput: (String) -> Unit,
    hint: String,
    focusRequester: FocusRequester?,
    mic: @Composable () -> Unit,
    onSend: () -> Unit,
) {
    AssistSurface(shape = RoundedCornerShape(28.dp)) {
        Column(
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = onSeeing != null, onClickLabel = seeingLabel) { onSeeing?.invoke() }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Icon(
                        imageVector = seeingIcon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = seeing,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onSpeak, modifier = Modifier.size(38.dp)) {
                    Icon(
                        imageVector = if (speakEnabled) HugeIcons.VolumeHigh else HugeIcons.VolumeOff,
                        contentDescription = speakLabel,
                        modifier = Modifier.size(19.dp),
                        tint = if (speakEnabled) AXON_CLAY else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (suggestions.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        // The row fades out at its right edge: there is more to scroll to.
                        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                    0.85f to Color.Black,
                                    1f to Color.Transparent,
                                ),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                            )
                        }
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    suggestions.forEach { (label, onClick) -> AssistSuggestion(label, onClick) }
                    Spacer(Modifier.width(24.dp))
                }
            }
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = assistField(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .draggable(
                                orientation = Orientation.Vertical,
                                state = rememberDraggableState(onHandleDrag),
                                onDragStopped = { onHandleDragStopped() },
                            )
                            .clickable(onClickLabel = stringResource(R.string.assist_shrink), onClick = onHandleTap),
                        contentAlignment = Alignment.Center,
                    ) {
                        me.rerere.rikkahub.ui.overlay.AxonOrb(state = orbState, size = 42.dp)
                    }
                    TextField(
                        value = input,
                        onValueChange = onInput,
                        modifier = Modifier
                            .weight(1f)
                            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
                        placeholder = {
                            Text(hint, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        },
                        textStyle = MaterialTheme.typography.bodyLarge,
                        maxLines = 4,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                            cursorColor = AXON_CLAY,
                        ),
                    )
                    mic()
                    AssistSendButton(enabled = input.isNotBlank(), onClick = onSend)
                }
            }
        }
    }
}

/** The panel's surface: the app's card colour, a hairline edge and a soft shadow, so it reads on any screen. */
@Composable
internal fun AssistSurface(shape: androidx.compose.ui.graphics.Shape, content: @Composable () -> Unit) {
    val dark = assistDark()
    Surface(
        shape = shape,
        // Dark: the floating family's graphite (the agent pill's), not the app's card tone.
        color = if (dark) ASSIST_GRAPHITE else MaterialTheme.appSurfaces.card,
        // The surface colour is not a scheme colour, so the content colour is set here; without
        // it icons drew in black on the dark card.
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 16.dp,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f),
        ),
        modifier = Modifier.fillMaxWidth(),
        content = content,
    )
}

/** True when the panel draws dark. */
@Composable
internal fun assistDark(): Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f

/** The field inside the panel: one step lighter than the panel (dark) or a soft paper (light). */
@Composable
internal fun assistField(): Color = if (assistDark()) ASSIST_GRAPHITE_RAISED else MaterialTheme.appSurfaces.raised

/** One thing to ask about the screen, as an outlined pill. */
@Composable
internal fun AssistSuggestion(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = assistField(),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

/** Send: a clay disc when there is something to send, a quiet one when not. */
@Composable
internal fun AssistSendButton(enabled: Boolean, onClick: () -> Unit) {
    val container by androidx.compose.animation.animateColorAsState(
        if (enabled) AXON_CLAY else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
        label = "send-container",
    )
    val content by androidx.compose.animation.animateColorAsState(
        if (enabled) AXON_CREAM else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        label = "send-content",
    )
    Box(
        modifier = Modifier
            .padding(start = 2.dp, end = 2.dp)
            .size(40.dp)
            .clip(CircleShape)
            .background(container)
            .clickable(enabled = enabled, onClickLabel = stringResource(R.string.assist_send), onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            HugeIcons.ArrowUp02,
            contentDescription = stringResource(R.string.assist_send),
            tint = content,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** An answer action: a small icon with its word. */
@Composable
internal fun AssistAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    AppQuietButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

/**
 * Compresses the captured screenshot to JPEG bytes for managed chat storage. The previous
 * implementation wrote into cacheDir/assist with no cleanup path: a user "Clear cache"
 * left the conversation's image part pointing at a deleted file, and screens of whatever
 * was on screen accumulated in app-private cache indefinitely. Managed upload storage is
 * reference-tracked, so cleanup follows conversation deletion instead.
 */
private fun compressScreenshot(bitmap: Bitmap?): ByteArray? {
    if (bitmap == null) return null
    return runCatching {
        ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        }
    }.onFailure { Log.w(TAG, "assist screenshot compression failed", it) }
        .getOrNull()
}

/** Waiting calls the panel sends to the chat: a question to answer, a job to review. */
private val ASSIST_CHAT_ONLY_TOOLS = setOf("ask_user", "schedule_job", "workflow_create", "workflow_update")

/** The panel's conversation id, or null (logged) when it is not a valid id. */
private fun parseAssistConversationId(id: String?): Uuid? = id?.let {
    runCatching { Uuid.parse(it) }
        .onFailure { e -> Log.w(TAG, "assist panel: bad conversation id", e) }
        .getOrNull()
}

/** One line of what a waiting call will do: its arguments, compacted. */
internal fun assistApprovalDetail(input: String): String? =
    input.replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() && it != "{}" }?.let {
        if (it.length > 160) it.take(159) + "…" else it
    }

/** The focused, editable, non-password field of the app in front; null when there is none. */
private fun focusedEditableField(): android.view.accessibility.AccessibilityNodeInfo? =
    me.rerere.rikkahub.service.RikkaAccessibilityService.instance
        ?.rootInActiveWindow
        ?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
        ?.takeIf { it.isEditable && !it.isPassword }

/** Time for the panel to close and the app below to get its focus back. */
private const val ASSIST_INSERT_SETTLE_MS = 450L

/**
 * Puts [text] into the focused text field of the app in front (after what is already typed),
 * through the accessibility service. Without the service, a focused field, or for a password
 * field, the text goes to the clipboard and a note says to paste it.
 */
internal suspend fun insertIntoFocusedField(app: android.content.Context, text: String) =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        val target = runCatching { focusedEditableField() }
            .onFailure { Log.w(TAG, "insert: focused field lookup failed", it) }.getOrNull()
        if (target != null) {
            val typed = if (target.isShowingHintText) "" else target.text?.toString().orEmpty()
            val joined = if (typed.isBlank()) text else typed.trimEnd() + " " + text
            val args = android.os.Bundle().apply {
                putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, joined)
            }
            if (target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return@withContext
        }
        val clipboard = app.getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Axon", text))
        android.widget.Toast.makeText(app, app.getString(R.string.assist_insert_copied), android.widget.Toast.LENGTH_LONG).show()
    }

/**
 * P9c - an assist launch that came by voice (the voice command action, or an assist launch that
 * says the owner did not want the keyboard): the panel listens at once.
 */
internal fun launchedByVoice(intent: Intent?): Boolean {
    intent ?: return false
    if (intent.action == Intent.ACTION_VOICE_COMMAND) return true
    return intent.hasExtra(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD) &&
        !intent.getBooleanExtra(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, true)
}

private val PAUSE_WORDS = setOf(
    "stop", "pause", "wait", "hold on", "stop it", "dayan", "gözlə", "dur",
    "стоп", "пауза", "подожди", "停", "暂停", "等等",
)

/** P9c - the whole utterance is a stop or pause word (any language the owner uses). */
internal fun isPauseUtterance(text: String): Boolean =
    text.lowercase().replace(Regex("[^\\p{L}\\s]"), " ").replace(Regex("\\s+"), " ").trim() in PAUSE_WORDS

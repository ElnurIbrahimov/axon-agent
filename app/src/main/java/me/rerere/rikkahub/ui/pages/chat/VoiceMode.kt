package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.R
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.withMicLanguage
import me.rerere.asr.providers.DashScopeASRController
import me.rerere.asr.providers.VolcengineASRController
import me.rerere.asr.providers.OpenAIRealtimeASRController
import me.rerere.asr.providers.newStreamingASRController
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.stripMarkdown
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

/** Lives above adaptive drawer branches, so resizing does not recreate the voice session. */
@Composable
fun rememberVoiceModeStarter(vm: ChatVM, settings: Settings): () -> Unit {
    val context = LocalContext.current.applicationContext
    val client = koinInject<OkHttpClient>()
    val asr = LocalASRState.current
    val tts = LocalTTSState.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val navController = me.rerere.rikkahub.ui.context.LocalNavController.current
    val permission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permission)
    val voice = vm.voiceSession
    val state by voice.state.collectAsStateWithLifecycle()
    val chatAssistantId = vm.conversation.collectAsStateWithLifecycle().value.assistantId
    val provider = voiceModeAsrProvider(settings, chatAssistantId)

    // The voice session (and its microphone foreground service) must
    // survive screen-off and app-switching. The old lifecycle-stop observer called
    // voice.stop() on exactly those events, so the M10 FGS was disposed the moment the
    // screen slept - defeating the "pocketed phone" flow it was added for. The session
    // now ends only via explicit End (or this composable leaving composition).
    DisposableEffect(voice) {
        onDispose { voice.stop() }
    }

    val start: () -> Unit = {
        val blocked = when {
            provider == null -> context.getString(R.string.chat_page_voice_configure_asr)
            !provider.supportsServerVadVoiceMode -> context.getString(R.string.chat_page_voice_unsupported_asr)
            settings.getCurrentChatModel() == null -> context.getString(R.string.chat_page_voice_select_model)
            asr.state.value.isRecording -> context.getString(R.string.chat_page_voice_finish_dictation)
            // Kept messages from before the app closed wait for Resume on their own; they do not block voice.
            vm.messageQueue.value.paused && vm.messageQueue.value.messages.any { !it.restored } ->
                context.getString(R.string.chat_page_voice_resume_queue)
            vm.conversation.value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            } -> context.getString(R.string.chat_page_voice_pending_tools)
            else -> null
        }
        when {
            blocked != null && provider == null -> toaster.show(
                message = blocked,
                action = com.dokar.sonner.TextToastAction(
                    text = context.getString(R.string.chat_page_voice_open_speech_settings),
                    onClick = { toast ->
                        toaster.dismiss(toast)
                        navController.navigate(me.rerere.rikkahub.Screen.SettingSpeech)
                    },
                ),
            )
            blocked != null -> toaster.show(message = blocked)
            !permission.allRequiredPermissionsGranted -> permission.requestPermissions()
            else -> {
                // Stream sentences into TTS while the reply generates
                // (flush on the first sentence of each reply). The old whole-reply speak
                // waited for the ENTIRE generation - first word 5-30 s after the user
                // stopped talking.
                var firstSentenceOfReply = true
                val streamTts = if (tts.isAvailable.value) StreamingTts(
                    beginReply = { firstSentenceOfReply = true },
                    speakSentence = { raw ->
                        var text = raw
                        if (settings.displaySetting.ttsOnlyReadQuoted) {
                            text = text.extractQuotedContentAsText() ?: text
                        }
                        if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                            text = text.removeBracketedContent() ?: text
                        }
                        text = text.stripMarkdown()
                        if (text.isNotBlank()) {
                            tts.speak(text, flushCalled = firstSentenceOfReply)
                            firstSentenceOfReply = false
                        }
                    },
                    isSpeaking = { tts.isSpeaking.value },
                    stop = { tts.stop() },
                ) else null
                voice.start(
                    createAsr = { createVoiceAsr(context, client, checkNotNull(provider)) },
                    speak = null,
                    stopSpeaking = tts::stop,
                    streamTts = streamTts,
                    liveReplyText = {
                        vm.conversation.value.currentMessages
                            .lastOrNull()
                            ?.takeIf { it.role == MessageRole.ASSISTANT && it.finishedAt == null }
                            ?.toText()
                    },
                )
            }
        }
    }

    // One-shot session notices (TTS degraded / silence nudge).
    LaunchedEffect(state.notice) {
        state.notice?.let { message ->
            toaster.show(message = message)
            voice.clearNotice()
        }
    }

    if (state.isActive) {
        // Voice-native approvals: while a tool approval is pending the
        // assistant speaks the ask, and utterances like "approve"/"deny" answer it.
        DisposableEffect(voice) {
            voice.utteranceInterceptor = cancellation@{ utterance ->
                val pending = vm.conversation.value.currentMessages
                    .asSequence()
                    .flatMap { it.parts.asSequence() }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .firstOrNull { it.isPending }
                    ?: return@cancellation false
                // Answered elsewhere meanwhile (the card, the shade, Telegram): it says so.
                fun answer(approved: Boolean, toolName: String?) = scope.launch {
                    if (!vm.answerToolApproval(pending.toolCallId, approved, "voice", me.rerere.rikkahub.service.ChatService.ApprovalScope.Once, toolName)) {
                        tts.speak(context.getString(R.string.tool_approval_already_handled), flushCalled = true)
                    }
                }
                when (parseVoiceDecision(utterance)) {
                    VoiceDecision.DENY -> {
                        answer(approved = false, toolName = null)
                    }
                    VoiceDecision.APPROVE -> if (voiceApprovalNeedsTap(pending.toolName)) {
                        tts.speak(
                            context.getString(R.string.chat_page_voice_approval_tap_required, humanToolName(pending.toolName)),
                            flushCalled = true,
                        )
                    } else {
                        answer(approved = true, toolName = pending.toolName)
                    }
                    VoiceDecision.UNCLEAR ->
                        tts.speak(context.getString(R.string.chat_page_voice_approval_unclear), flushCalled = true)
                }
                // While an approval is pending, every utterance answers it (or is asked again).
                true
            }
            onDispose { voice.utteranceInterceptor = null }
        }
        val pendingApproval by androidx.compose.runtime.produceState<Pair<String, String>?>(null) {
            vm.conversation.collect { conv ->
                value = conv.currentMessages.asSequence()
                    .flatMap { it.parts.asSequence() }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .firstOrNull { it.isPending }
                    ?.let { it.toolCallId to it.toolName }
            }
        }
        LaunchedEffect(pendingApproval?.first) {
            val (_, tool) = pendingApproval ?: return@LaunchedEffect
            tts.speak(context.getString(R.string.chat_page_voice_approval_ask, humanToolName(tool)), flushCalled = true)
        }

        // The session runs in a microphone foreground service instead of
        // pinning the screen on: screen-off / app-switch keeps capture + spoken replies
        // alive, and the chip carries the live phase while backgrounded.
        val fgsContext = LocalContext.current
        DisposableEffect(fgsContext) {
            me.rerere.rikkahub.service.VoiceSessionForegroundService.start(fgsContext)
            onDispose { me.rerere.rikkahub.service.VoiceSessionForegroundService.stop(fgsContext) }
        }
        // Resolve the phase label
        // through the configuration-aware composable accessor instead of reading strings
        // off the LocalContext value inside the effect.
        val phaseText = stringResource(
            when (state.phase) {
                VoicePhase.Connecting -> R.string.chat_page_voice_connecting
                VoicePhase.Listening -> R.string.chat_page_voice_listening
                VoicePhase.Transcribing -> R.string.chat_page_voice_transcribing
                VoicePhase.Speaking -> R.string.chat_page_voice_speaking
                else -> R.string.voice_fgs_text
            },
        )
        LaunchedEffect(state.phase, phaseText) {
            me.rerere.rikkahub.service.VoiceSessionForegroundService.update(fgsContext, phaseText)
        }
    }
    return start
}

/**
 * Voice mode's speech engine, with the mic language (long-press the mic) of the chat's own
 * assistant ([assistantId]; the current one when the chat names none it knows): voice mode used to
 * ignore it and listen in the engine's own default.
 */
internal fun voiceModeAsrProvider(settings: Settings, assistantId: kotlin.uuid.Uuid?): ASRProviderSetting? {
    val assistant = assistantId?.let { settings.getAssistantById(it) } ?: settings.getCurrentAssistant()
    return settings.getSelectedASRProvider()?.withMicLanguage(assistant.micLanguage)
}

private fun createVoiceAsr(context: Context, client: OkHttpClient, provider: ASRProviderSetting): ASRController {
    val delegate = when (provider) {
        is ASRProviderSetting.OpenAIRealtime -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            OpenAIRealtimeASRController(context, client, provider)
        }
        is ASRProviderSetting.DashScope -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            DashScopeASRController(context, client, provider)
        }
        is ASRProviderSetting.Volcengine -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            VolcengineASRController(context, client, provider)
        }
        is ASRProviderSetting.Deepgram,
        is ASRProviderSetting.ElevenLabsScribe,
        is ASRProviderSetting.AssemblyAI,
        is ASRProviderSetting.Soniox -> checkNotNull(newStreamingASRController(context, client, provider)) {
            context.getString(R.string.chat_page_voice_configure_key)
        }
        else -> error(context.getString(R.string.chat_page_voice_no_endpointing))
    }
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build())
        .build()
    return object : ASRController by delegate {
        override fun start(onTranscriptChange: (String) -> Unit) {
            check(audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                context.getString(R.string.chat_page_voice_mic_busy)
            }
            delegate.start(onTranscriptChange)
        }

        override fun dispose() {
            try { delegate.dispose() } finally { audioManager.abandonAudioFocusRequest(focus) }
        }
    }
}

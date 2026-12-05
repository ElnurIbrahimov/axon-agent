package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent

/**
 * SOTA round C - auto-play TTS with streaming voice.
 *
 * Two modes:
 * - Streaming (auto-play on and `streamTtsWhileGenerating` enabled): completed sentences
 *   are fed to TTS append-mode as the model writes, so speech starts seconds in instead
 *   of after the whole reply. On completion only the tail is flushed.
 * - Legacy: the whole reply is spoken once after generation completes (kept for
 *   quote-filtered reads, disabled streaming, or when voice mode owns the audio).
 */
@Composable
fun TTSAutoPlay(vm: ChatVM, setting: Settings, conversation: Conversation) {
    // Off: nothing below speaks, and its reply text and effect keys would be rebuilt every tick.
    if (!setting.displaySetting.autoPlayTTSAfterGeneration) return
    val tts = LocalTTSState.current
    val currentConversation by rememberUpdatedState(conversation)
    val updatedSetting by rememberUpdatedState(setting)
    val voiceSessionState by vm.voiceSession.state.collectAsStateWithLifecycle()

    val streamer = remember { TtsSentenceStreamer() }
    var fedText by remember { mutableStateOf("") }
    var streamedThisTurn by remember { mutableStateOf(false) }
    var firstChunkSpoken by remember { mutableStateOf(false) }

    val lastAssistant = conversation.currentMessages.lastOrNull()
        ?.takeIf { it.role == MessageRole.ASSISTANT }
    val streamingActive = lastAssistant?.finishedAt == null
    val streamingEnabled = setting.displaySetting.autoPlayTTSAfterGeneration &&
        setting.displaySetting.streamTtsWhileGenerating &&
        !setting.displaySetting.ttsOnlyReadQuoted &&
        // The stream path cannot apply the brackets filter
        // (brackets span deltas), so it falls back to whole-reply speak, which does.
        !setting.displaySetting.ttsOnlyReadOutsideBrackets &&
        !voiceSessionState.isActive

    // Feed deltas while the turn is still streaming. Keyed on the full text so every
    // grown snapshot re-runs this with the newest content.
    LaunchedEffect(lastAssistant?.id, lastAssistant?.toText(), streamingActive) {
        if (!streamingEnabled || !streamingActive) return@LaunchedEffect
        val text = lastAssistant?.toText() ?: return@LaunchedEffect
        if (text.isBlank()) return@LaunchedEffect
        if (!text.startsWith(fedText)) {
            // A rewrite (regenerate / failover reset) - restart the splitter cleanly.
            streamer.reset()
            fedText = ""
            firstChunkSpoken = false
            streamedThisTurn = false
        }
        if (text.length <= fedText.length) return@LaunchedEffect
        val delta = text.substring(fedText.length)
        fedText = text
        for (sentence in streamer.feedDelta(delta)) {
            tts.speak(sentence, flushCalled = !firstChunkSpoken)
            firstChunkSpoken = true
            streamedThisTurn = true
        }
    }

    // On generation end: flush the streamed tail, or keep the legacy whole-reply speak.
    LaunchedEffect(Unit) {
        vm.generationDoneFlow.collect { conversationId ->
            if (conversationId != currentConversation.id) {
                // The user switched conversations mid-stream:
                // flush the old turn's already-buffered tail instead of dropping it (the
                // already-spoken sentences are done; only the buffer was lost before). Not while
                // this chat's own reply streams: the reset made it read aloud from the start again.
                val ownLast = currentConversation.currentMessages.lastOrNull()
                if (flushOnOtherChatDone(streamedThisTurn, ownReplyFinished(ownLast))) {
                    for (sentence in streamer.finish()) {
                        tts.speak(sentence, flushCalled = !firstChunkSpoken)
                        firstChunkSpoken = true
                    }
                    streamer.reset()
                    fedText = ""
                    streamedThisTurn = false
                    firstChunkSpoken = false
                }
                return@collect
            }
            if (streamedThisTurn) {
                // The finalize emission can carry the last text delta that never reached
                // the feed effect (it flips streamingActive off in the same update).
                val finalText = currentConversation.currentMessages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }
                    ?.toText()
                    .orEmpty()
                if (finalText.startsWith(fedText) && finalText.length > fedText.length) {
                    for (sentence in streamer.feedDelta(finalText.substring(fedText.length))) {
                        tts.speak(sentence, flushCalled = !firstChunkSpoken)
                        firstChunkSpoken = true
                    }
                }
                for (sentence in streamer.finish()) {
                    tts.speak(sentence, flushCalled = !firstChunkSpoken)
                    firstChunkSpoken = true
                }
                streamer.reset()
                fedText = ""
                streamedThisTurn = false
                firstChunkSpoken = false
                return@collect
            }
            if (!vm.voiceSession.state.value.isActive &&
                updatedSetting.displaySetting.autoPlayTTSAfterGeneration
            ) {
                val lastMessage = currentConversation.currentMessages.lastOrNull()
                if (lastMessage != null && lastMessage.role == MessageRole.ASSISTANT) {
                    val text = lastMessage.toText()
                    var textToSpeak = text
                    if (updatedSetting.displaySetting.ttsOnlyReadQuoted) {
                        textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                    }
                    if (updatedSetting.displaySetting.ttsOnlyReadOutsideBrackets) {
                        textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                    }
                    if (textToSpeak.isNotBlank()) {
                        tts.speak(textToSpeak)
                    }
                }
            }
        }
    }
}

/** This chat's reply is done: its last message is not an assistant reply, or that reply has finished. */
internal fun ownReplyFinished(last: UIMessage?): Boolean =
    last == null || last.role != MessageRole.ASSISTANT || last.finishedAt != null

/**
 * Another chat finished: flush and reset the streamed turn only when it is no longer this chat's
 * own streaming reply (he switched away mid-stream).
 */
internal fun flushOnOtherChatDone(streamedThisTurn: Boolean, ownReplyFinished: Boolean): Boolean =
    streamedThisTurn && ownReplyFinished

package me.rerere.rikkahub.service.bubble

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.activity.EXTRA_REPLY_CONVERSATION_ID
import me.rerere.rikkahub.ui.activity.QuickAskActivity
import kotlin.uuid.Uuid

/**
 * Drives the floating reply bubble from the chats' running replies, whether the app is open,
 * the setting and the "display over other apps" permission. No polling: it reacts to the
 * replies starting and ending, plus one timer for the "done" moment.
 */
class ReplyBubbleController(
    private val context: Context,
    private val chatService: ChatService,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
) {
    private val _permissionWanted = MutableStateFlow(false)

    /** A reply ran while the app was away and the bubble lacked its permission: the chat offers it. */
    val permissionWanted: StateFlow<Boolean> = _permissionWanted.asStateFlow()

    private val running = MutableStateFlow<List<Uuid>>(emptyList())
    private val done = MutableStateFlow<Map<Uuid, Long>>(emptyMap())
    private val needsYou = MutableStateFlow<Set<Uuid>>(emptySet())
    private val failed = MutableStateFlow<Map<Uuid, Long>>(emptyMap())
    private val dismissed = MutableStateFlow<Set<Uuid>>(emptySet())
    private val clock = MutableStateFlow(0L)
    private var started = false

    fun start() {
        if (started) return
        started = true
        appScope.launch(Dispatchers.Main) {
            chatService.getConversationJobs()
                .map { jobs ->
                    jobs.keys.filter { id ->
                        isBubbleChat(
                            headless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(id),
                            conversation = chatService.getConversationFlow(id).value,
                        )
                    }.toSet()
                }
                .distinctUntilChanged()
                .collect { now ->
                val before = running.value
                val ended = before.filterNot { it in now }
                val begun = now.filterNot { it in before }
                running.value = before.filter { it in now } + begun
                // A new reply in a chat brings back a bubble that was dragged away, and ends
                // its wait for the owner (an approval resumes the reply).
                if (begun.isNotEmpty()) {
                    dismissed.update { it - begun.toSet() }
                    needsYou.update { it - begun.toSet() }
                }
                if (ended.isNotEmpty() && !chatService.isForeground.value) {
                    val t = System.currentTimeMillis()
                    val states = ended.associateWith { id ->
                        endedState(chatService.getConversationFlow(id).value.currentMessages.lastOrNull())
                    }
                    needsYou.update { it + states.filterValues { s -> s == BubbleState.NEEDS_YOU }.keys }
                    failed.update { old ->
                        old.filterValues { t - it < BUBBLE_FAILED_SHOW_MS } +
                            states.filterValues { s -> s == BubbleState.FAILED }.keys.associateWith { t }
                    }
                    done.update { old ->
                        old.filterValues { t - it < BUBBLE_DONE_SHOW_MS } +
                            states.filterValues { s -> s == BubbleState.DONE }.keys.associateWith { t }
                    }
                    launch {
                        delay(BUBBLE_DONE_SHOW_MS)
                        clock.value = System.currentTimeMillis()
                        delay(BUBBLE_FAILED_SHOW_MS - BUBBLE_DONE_SHOW_MS)
                        clock.value = System.currentTimeMillis()
                    }
                }
            }
        }
        appScope.launch(Dispatchers.Main) {
            val enabledFlow = settingsStore.settingsFlow.map { it.displaySetting.replyBubble }.distinctUntilChanged()
            val goneFlow = combine(dismissed, clock) { gone, _ -> gone }
            val endedFlow = combine(done, needsYou, failed) { doneAt, waiting, failedAt -> Triple(doneAt, waiting, failedAt) }
            // The assistant's own bubble shows the chat it holds: that chat gets no second bubble.
            val goneOrHeld = combine(goneFlow, me.rerere.rikkahub.assist.AssistBubble.holding) { gone, held ->
                held?.let { id ->
                    runCatching { Uuid.parse(id) }.onFailure { Log.w("ReplyBubble", "bad held chat id", it) }.getOrNull()
                }?.let { gone + it } ?: gone
            }
            combine(running, chatService.isForeground, enabledFlow, endedFlow, goneOrHeld) { run, foreground, enabled, ended, gone ->
                val permitted = ReplyBubble.canShow(context)
                if (bubbleWantsPermission(enabled, permitted, foreground, run)) _permissionWanted.value = true
                // A chat stays amber only while its step still waits (deleted, answered elsewhere: gone).
                val stillWaiting = ended.second.filterTo(mutableSetOf()) { id ->
                    endedState(chatService.getConversationFlow(id).value.currentMessages.lastOrNull()) == BubbleState.NEEDS_YOU
                }
                if (stillWaiting.size != ended.second.size) needsYou.value = stillWaiting
                bubbleView(
                    enabled, permitted, foreground, run, ended.first, System.currentTimeMillis(), gone,
                    needsYou = stillWaiting,
                    failed = ended.third,
                )
            }.distinctUntilChanged().collect { view ->
                when (view) {
                    BubbleView.Hidden -> ReplyBubble.hide(context)
                    is BubbleView.Shown -> ReplyBubble.show(
                        context = context,
                        view = view,
                        onTap = ::open,
                        onDismiss = { shown -> dismissed.update { it + shown.conversationId } },
                    )
                }
            }
        }
    }

    /** The chat asked once; it does not ask again. */
    fun permissionAsked() {
        _permissionWanted.value = false
    }

    private fun open(view: BubbleView.Shown) {
        runCatching {
            context.startActivity(
                Intent(context, QuickAskActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(EXTRA_REPLY_CONVERSATION_ID, view.conversationId.toString())
                },
            )
        }.onFailure { Log.w("ReplyBubble", "reply sheet launch failed", it) }
    }
}

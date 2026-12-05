package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.WRAP_UP_BUDGET_MS
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the await-pattern bug that misclassified every successful LLM-mode cron run
 * as `timed_out` for 15 minutes.
 *
 * The naive form
 *
 *     val finished = withTimeoutOrNull(cap) { flow.first { it == null } }
 *     if (finished == null) /* timeout */
 *
 * is broken: `.first { it == null }` returns the matched value (null), so the block's
 * return value is null on SUCCESS — and `withTimeoutOrNull` also returns null on
 * TIMEOUT. The two paths are indistinguishable without a sentinel.
 *
 * [awaitGenerationTerminal] uses a `Unit` sentinel so success returns `Unit` and timeout
 * returns `null`. Reverting the helper to the naive form fails these tests.
 */
class CronJobWorkerLlmAwaitTest {

    @Test
    fun `success when flow value is already null at subscribe time`() = runBlocking {
        val state = MutableStateFlow<Job?>(null)
        assertTrue(
            "an already-terminal generation flow must report success",
            awaitGenerationTerminal(state, timeoutMs = 1_000L),
        )
    }

    @Test
    fun `success when flow transitions from running job to null before cap`() = runBlocking {
        val state = MutableStateFlow<Job?>(Job())
        val deferred = async { awaitGenerationTerminal(state, timeoutMs = 5_000L) }
        // Yield long enough for the deferred to subscribe before the flow flips.
        delay(50L)
        state.value = null
        assertTrue(
            "a generation that finishes inside the cap must report success",
            deferred.await(),
        )
    }

    @Test
    fun `timeout when flow never goes null`() = runBlocking {
        val state = MutableStateFlow<Job?>(Job())
        assertFalse(
            "a generation that never terminates must report timeout",
            awaitGenerationTerminal(state, timeoutMs = 100L),
        )
    }

    /**
     * A cron run follows its own turn's ticket, not "the chat's job is gone": a run sent into a
     * chat parked on an approval or with a paused queue is queued and never starts, and the old
     * wait saw no job at once and recorded success with nothing written.
     */
    @Test
    fun `a run whose turn never starts is reported as not started`() = runBlocking {
        assertEquals(OwnTurnWait.NOT_STARTED, awaitOwnTurn(TurnTicket(), startWaitMs = 50L, finishWaitMs = 1_000L))
    }

    @Test
    fun `a run whose message was dropped is reported as not started`() = runBlocking {
        val dropped = TurnTicket().apply { drop() }
        assertEquals(OwnTurnWait.NOT_STARTED, awaitOwnTurn(dropped, startWaitMs = 1_000L, finishWaitMs = 1_000L))
    }

    @Test
    fun `a run whose turn starts but never ends times out`() = runBlocking {
        val running = TurnTicket().apply {
            started.complete(Unit)
            userMessageId = Uuid.random()
        }
        assertEquals(OwnTurnWait.TIMED_OUT, awaitOwnTurn(running, startWaitMs = 1_000L, finishWaitMs = 50L))
    }

    @Test
    fun `a run whose own turn ends is finished`() = runBlocking {
        val ticket = TurnTicket()
        val waited = async { awaitOwnTurn(ticket, startWaitMs = 5_000L, finishWaitMs = 5_000L) }
        delay(20L)
        ticket.started.complete(Unit)
        ticket.userMessageId = Uuid.random().also { ticket.saved.complete(it) }
        delay(20L)
        ticket.finished.complete(Unit)
        assertEquals(OwnTurnWait.FINISHED, waited.await())
    }

    @Test
    fun `a run cancelled while its message was being saved did not start`() = runBlocking {
        // The id is set before the save; only a save that went through counts as a turn.
        val cut = TurnTicket().apply {
            started.complete(Unit)
            userMessageId = Uuid.random()
            drop()
        }
        assertEquals(OwnTurnWait.NOT_STARTED, awaitOwnTurn(cut, startWaitMs = 1_000L, finishWaitMs = 1_000L))
    }

    @Test
    fun `a promoted run also waits out a forced stop's wrap-up`() {
        // The wrap-up may run up to WRAP_UP_BUDGET_MS past the turn's own limit.
        assertEquals(20L * 60_000L + WRAP_UP_BUDGET_MS, cronFinishWaitMs(waitMs = 20L * 60_000L, promoted = true))
        assertEquals("not promoted: WorkManager's ceiling still rules", 9L * 60_000L, cronFinishWaitMs(waitMs = 9L * 60_000L, promoted = false))
    }

    @Test
    fun `a run not promoted keeps its start wait and finish wait under the worker's ceiling`() {
        val startWaited = 30_000L
        assertEquals(
            "30 s waiting to start leaves 8.5 min of the 9 min ceiling",
            9L * 60_000L - startWaited,
            cronFinishWaitMs(waitMs = 9L * 60_000L, promoted = false, startWaitedMs = startWaited),
        )
        assertEquals(
            "a shorter turn budget still gets its whole time",
            5L * 60_000L,
            cronFinishWaitMs(waitMs = 5L * 60_000L, promoted = false, startWaitedMs = startWaited),
        )
        assertEquals(
            "a foreground run has no ceiling to keep",
            20L * 60_000L + WRAP_UP_BUDGET_MS,
            cronFinishWaitMs(waitMs = 20L * 60_000L, promoted = true, startWaitedMs = startWaited),
        )
    }

    @Test
    fun `the finish wait is worked out once the turn started`() = runBlocking {
        val ticket = TurnTicket()
        var readAfterStart: Boolean? = null
        val waited = async {
            awaitOwnTurn(ticket, startWaitMs = 5_000L) {
                readAfterStart = ticket.started.isCompleted
                5_000L
            }
        }
        delay(20L)
        ticket.started.complete(Unit)
        ticket.saved.complete(Uuid.random())
        ticket.finished.complete(Unit)
        assertEquals(OwnTurnWait.FINISHED, waited.await())
        assertEquals(true, readAfterStart)
    }

    @Test
    fun `a run stuck behind a running reply says the chat was busy and may retry`() {
        val running = MessageQueueState(messages = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("the brief")))))
        val busy = cronNotStarted(generating = true, queue = running)
        assertEquals(CRON_RUN_CHAT_BUSY, busy.note)
        assertTrue("a later try can get in", busy.retryable)

        val paused = cronNotStarted(generating = true, queue = running.copy(paused = true))
        assertEquals("a paused queue waits for him", CRON_RUN_NOT_STARTED, paused.note)
        assertFalse(paused.retryable)

        val parked = cronNotStarted(generating = false, queue = running)
        assertEquals("nothing running: an approval holds it", CRON_RUN_NOT_STARTED, parked.note)
        assertFalse(parked.retryable)
    }

    @Test
    fun `the brief does not reuse a chat parked on an approval or a paused queue`() {
        val pending = UIMessagePart.Tool(toolCallId = "c1", toolName = "calendar_write", input = "{}")
        val parked = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                MessageNode.of(UIMessage.user("add lunch")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending.copy(approvalState = ToolApprovalState.Pending)))),
            ),
        )
        val idle = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(UIMessage.user("hi")), MessageNode.of(UIMessage.assistant("Good morning"))),
        )
        val queued = MessageQueueState(messages = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("later")))))
        assertFalse("a tool waits for his answer", briefChatReusable(parked, queueState = null))
        assertFalse("a paused queue holds a message", briefChatReusable(idle, queued.copy(paused = true)))
        assertTrue("a running queue is fine", briefChatReusable(idle, queued))
        assertTrue("a paused but empty queue is fine", briefChatReusable(idle, MessageQueueState(paused = true)))
        val kept = MessageQueueState(paused = true, messages = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("kept")), restored = true)))
        assertTrue("a paused queue holding only kept messages (held for his Resume) is fine", briefChatReusable(idle, kept))
        assertTrue("no session", briefChatReusable(idle, queueState = null))
    }

    @Test
    fun `naive pattern returns null on BOTH success and timeout — documents the bug`() = runBlocking {
        // Success path: predicate matches the null value → block returns null.
        val successFlow = MutableStateFlow<Job?>(null)
        val finishedOnSuccess = withTimeoutOrNull(1_000L) { successFlow.first { it == null } }
        assertNull("naive form returns null on success — that's the bug", finishedOnSuccess)

        // Timeout path: predicate never matches → withTimeoutOrNull returns null.
        val timeoutFlow = MutableStateFlow<Job?>(Job())
        val finishedOnTimeout = withTimeoutOrNull(50L) { timeoutFlow.first { it == null } }
        assertNull("naive form returns null on timeout — same value, different meaning", finishedOnTimeout)
        // From the return value alone the two outcomes cannot be distinguished.
    }
}

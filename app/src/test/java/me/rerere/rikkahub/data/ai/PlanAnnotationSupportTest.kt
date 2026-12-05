package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import me.rerere.ai.ui.limitContext
import org.junit.Test

/** The plan annotation rides the last assistant message (pure). */
class PlanAnnotationSupportTest {

    @Test
    fun `decoration attaches to the last assistant message and replaces an old plan`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))
        val assistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("working")),
            annotations = listOf(UIMessageAnnotation.Plan(listOf("old"))),
        )
        val plan = UIMessageAnnotation.Plan(listOf("a", "b"), listOf(PlanStatus.RUNNING, PlanStatus.PENDING))
        val decorated = withPlanAnnotation(listOf(user, assistant), plan)
        val lastPlan = decorated.last().annotations.filterIsInstance<UIMessageAnnotation.Plan>().single()
        assertEquals(listOf("a", "b"), lastPlan.steps)
        assertEquals(listOf(PlanStatus.RUNNING, PlanStatus.PENDING), lastPlan.statuses)
        // user message untouched
        assertTrue(decorated.first().annotations.isEmpty())
    }

    @Test
    fun `decoration is a no-op without a plan or an assistant message`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))
        assertEquals(listOf(user), withPlanAnnotation(listOf(user), null))
        val plan = UIMessageAnnotation.Plan(listOf("a"))
        assertEquals(listOf(user), withPlanAnnotation(listOf(user), plan))
    }

    private fun planCall(steps: String, speaker: kotlin.uuid.Uuid? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        speakerId = speaker,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "p-$steps",
                toolName = me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME,
                input = """{"plan":[{"step":"$steps","status":"running"}]}""",
                output = listOf(UIMessagePart.Text("ok")),
            ),
        ),
    )

    @Test
    fun `a step-0 rewind leaves the previous turn's reply without this turn's plan`() {
        val earlier = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("old answer")))
        val now = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("new task")))
        val messages = listOf(earlier, now)
        assertEquals(messages, withPlanAnnotation(messages, UIMessageAnnotation.Plan(listOf("a"))))
    }

    @Test
    fun `in a room a peer's plan is not this member's`() {
        val self = kotlin.uuid.Uuid.random()
        val peer = kotlin.uuid.Uuid.random()
        val owner = me.rerere.ai.ui.ReplyOwner(speakerId = self, untaggedIsMine = false)
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("go")))
        val messages = listOf(user, planCall("mine", self), planCall("peer's", peer))

        assertEquals(listOf("mine"), turnPlan(messages, null, owner)?.steps)
        assertEquals(listOf("peer's"), turnPlan(messages, null)?.steps)
    }

    @Test
    fun `a compaction summary at the head survives the message limit`() {
        val summary = ContextCompactionView.summaryMessage(
            me.rerere.rikkahub.data.model.ConversationCompaction(
                conversationId = kotlin.uuid.Uuid.random(),
                summary = "earlier facts",
                tailStartNodeId = null,
                sourceEndNodeId = kotlin.uuid.Uuid.random(),
                summaryModelId = kotlin.uuid.Uuid.random(),
                isAuto = true,
                sourceTokenEstimate = 1000,
                createdAt = java.time.Instant.parse("2026-11-01T10:00:00Z"),
            ),
        )
        val tail = (1..30).map { i ->
            UIMessage(role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("m$i")))
        }
        val limited = (listOf(summary) + tail).limitContextKeepingSummary(10)

        assertEquals(summary, limited.first())
        assertTrue(limited.size <= 10)
        assertEquals(tail.last(), limited.last())
        // Without a summary at the head it is plain limitContext.
        assertEquals(tail.limitContext(10), tail.limitContextKeepingSummary(10))
    }
}

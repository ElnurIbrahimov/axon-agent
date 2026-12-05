package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** A long empty-state message becomes a short serif line and a sans detail; a short one stays whole. */
class EmptyStateTextTest {

    @Test
    fun `a short line stays whole`() {
        assertEquals("No favorites yet" to null, splitEmptyStateText("No favorites yet"))
        assertEquals("Nothing to check this week" to null, splitEmptyStateText("  Nothing to check this week "))
    }

    @Test
    fun `a headline sentence and its instructions split at the first full stop`() {
        assertEquals(
            "No runs yet." to "Cron jobs, workflows, sub-agents and automations appear here.",
            splitEmptyStateText("No runs yet. Cron jobs, workflows, sub-agents and automations appear here."),
        )
        assertEquals(
            "Artifacts you save from chat appear here." to
                "Ask the assistant to build a small app or render a page, then tap Save in its preview.",
            splitEmptyStateText(
                "Artifacts you save from chat appear here. Ask the assistant to build a small app or render a page, then tap Save in its preview.",
            ),
        )
    }

    @Test
    fun `a dash splits too, and the detail starts with a capital`() {
        assertEquals(
            "No research yet" to "Ask the assistant a deep-research question.",
            splitEmptyStateText("No research yet - ask the assistant a deep-research question."),
        )
    }

    @Test
    fun `a Chinese full stop splits and stays on the headline`() {
        val detail = "定时任务、工作流、子代理和自动化都会显示在这里，方便你随时查看它们的状态和结果，也可以在设置里管理它们。"
        val (head, tail) = splitEmptyStateText("还没有运行记录。$detail")
        assertEquals("还没有运行记录。", head)
        assertEquals(detail, tail)
    }

    @Test
    fun `a long message with no early break stays whole`() {
        val text = "This is one long sentence about what will show up on this page once the assistant has done some work for you"
        assertEquals(text to null, splitEmptyStateText(text))
    }
}

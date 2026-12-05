package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** M7b - one gentle "how did it go?" in the week after a dated event, never twice. */
class MemoryFollowUpTest {

    private val today = LocalDate.of(2026, 11, 20)

    private fun event(id: Int, day: LocalDate, extra: String = "") =
        AssistantMemory(id = id, content = "event $id", tags = "kind:event,event:$day$extra")

    @Test
    fun `past events of the last week are offered once, newest first`() {
        val rows = listOf(
            event(1, today.minusDays(1)),
            event(2, today.minusDays(3)),
            event(3, today),
            event(4, today.plusDays(2)),
            event(5, today.minusDays(9)),
            event(6, today.minusDays(2), ",asked:outcome"),
            event(7, today.minusDays(4), ",archived"),
            event(8, today.minusDays(5)),
            event(9, today.minusDays(6)),
            AssistantMemory(id = 10, content = "no day", tags = "kind:fact"),
        )
        assertEquals(listOf(1, 2, 8), eventsToFollowUp(rows, today).map { it.id })
        assertEquals(emptyList<String>(), userTags("kind:event,event:2026-11-19,asked:outcome"))
    }
}

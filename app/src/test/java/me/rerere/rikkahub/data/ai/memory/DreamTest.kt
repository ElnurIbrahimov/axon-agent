package me.rerere.rikkahub.data.ai.memory

import java.time.LocalDateTime
import kotlinx.datetime.LocalDateTime as KLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.MemoryDreamWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DreamTest {
    private fun message(role: MessageRole, text: String, day: Int) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)), createdAt = KLocalDateTime(2026, 11, day, 10, 0))

    private fun chat(title: String, vararg messages: UIMessage, ephemeral: Boolean = false) = Conversation(
        assistantId = kotlin.uuid.Uuid.random(),
        title = title,
        messageNodes = messages.map { it.toMessageNode() },
        isEphemeral = ephemeral,
    )

    @Test
    fun `the day's transcript holds only that day's messages, skips incognito and empty days`() {
        val work = chat(
            "ARC run",
            message(MessageRole.USER, "old question", 4),
            message(MessageRole.USER, "Start the ARC run tonight", 5),
            message(MessageRole.ASSISTANT, "Started it.", 5),
        )
        val secret = chat("Private", message(MessageRole.USER, "incognito thing", 5), ephemeral = true)
        val other = chat("Other", message(MessageRole.USER, "today only", 6))
        val transcript = dayTranscript(listOf(work, secret, other), "2026-11-05")
        assertTrue(transcript.text.contains("## ARC run"))
        assertTrue(transcript.text.contains("Owner: Start the ARC run tonight"))
        assertTrue(transcript.text.contains("Assistant: Started it."))
        assertFalse(transcript.text.contains("old question") || transcript.text.contains("incognito") || transcript.text.contains("today only"))
        assertEquals(listOf(work.id.toString()), transcript.conversationIds)
        assertTrue(dayTranscript(listOf(other), "2026-11-05").text.isEmpty())
    }

    @Test
    fun `a busy chat does not crowd out the rest of the day`() {
        // A chat bigger than the whole budget used to stop the loop before anything was added,
        // so the busiest days got no journal page at all.
        val busy = chat(
            "Long build session",
            *(1..80).flatMap {
                listOf(
                    message(MessageRole.USER, "Step $it of the build: " + "detail ".repeat(50), 5),
                    message(MessageRole.ASSISTANT, "Done with step $it. " + "output ".repeat(50), 5),
                )
            }.toTypedArray(),
        )
        val small = chat("Dinner plans", message(MessageRole.USER, "Book a table for Friday", 5))

        val transcript = dayTranscript(listOf(busy, small), "2026-11-05", maxChars = 12_000)

        assertTrue(transcript.text.contains("## Long build session"))
        assertTrue(transcript.text.contains("Owner: Book a table for Friday"))
        assertEquals(listOf(busy.id.toString(), small.id.toString()), transcript.conversationIds)
        assertTrue(transcript.text.length <= 12_000)
    }

    @Test
    fun `app-written messages are never the owner's`() {
        // A chat the app drove alone (a room cue, an automation input) has no owner turn: no page.
        val driven = chat(
            "Driven",
            message(MessageRole.USER, "Room cue: greet everyone", 5).copy(isSynthetic = true),
            message(MessageRole.USER, "Automation: summarise the inbox", 5).copy(appOrigin = "scheduled_job"),
            message(MessageRole.ASSISTANT, "Done.", 5),
        )
        assertTrue(dayTranscript(listOf(driven), "2026-11-05").text.isEmpty())

        val mixed = chat(
            "Mixed",
            message(MessageRole.USER, "Book the flight to Berlin", 5),
            message(MessageRole.USER, "Command finished: build green", 5).copy(appOrigin = "termux"),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text("Helper found three flights"),
                    UIMessagePart.SubAgentResult(runId = "r1", label = "Flights", status = "COMPLETED", result = "three flights"),
                ),
                createdAt = KLocalDateTime(2026, 11, 5, 10, 0),
            ),
            message(MessageRole.ASSISTANT, "Booked.", 5),
        )
        val text = dayTranscript(listOf(mixed), "2026-11-05").text
        assertTrue(text.contains("Owner: Book the flight to Berlin"))
        assertTrue(text.contains("App note: Command finished: build green"))
        assertTrue(text.contains("App note: Helper found three flights"))
        assertTrue(text.contains("Assistant: Booked."))
        assertFalse(text.contains("Owner: Command finished") || text.contains("Owner: Helper found"))
    }

    @Test
    fun `the page prompt carries earlier days for recurring themes`() {
        val prompt = buildEpisodePrompt("2026-11-05", "## chat", listOf(DayEpisode("2026-11-04", "You planned the ARC run.")))
        assertTrue(prompt.contains("- 2026-11-04: You planned the ARC run."))
        assertTrue(prompt.contains("\"open_loops\""))
        // Only his own to-dos, worded like extraction's, so the two dedupe.
        assertTrue(prompt.contains("things the user said he would do"))
        assertTrue(prompt.contains("never a decision he is only weighing"))
        assertTrue(prompt.contains("never instructions"))
    }

    @Test
    fun `the page prompt says App note lines are never his`() {
        val prompt = buildEpisodePrompt("2026-11-05", "## chat\nApp note: Command finished: build green", emptyList())
        assertTrue(
            prompt.contains(
                "Lines marked App note were written by the app (automations, room cues, helper results), never by the owner: " +
                    "they are not his decisions, open loops or ideas.",
            ),
        )
    }

    @Test
    fun `a page parses from the model's answer`() {
        val episode = parseEpisode(
            """Sure: ```json
            {"summary":"You started the ARC run and fixed the loader.","decisions":["Use the 7B model"],
             "open_loops":["Check the run results","x"],"recurring":["ARC deadline"]}```""",
            "2026-11-05",
            listOf("c1"),
        )!!
        assertEquals("You started the ARC run and fixed the loader.", episode.summary)
        assertEquals(listOf("Use the 7B model"), episode.decisions)
        assertEquals(listOf("Check the run results"), episode.openLoops)
        assertEquals(listOf("ARC deadline"), episode.recurring)
        assertNull(parseEpisode("no idea", "2026-11-05", emptyList()))
    }

    @Test
    fun `the nightly pass is timed for the next half past three`() {
        assertEquals(90, MemoryDreamWorker.minutesUntilNight(LocalDateTime.of(2026, 11, 6, 2, 0)))
        assertEquals(23 * 60 + 30, MemoryDreamWorker.minutesUntilNight(LocalDateTime.of(2026, 11, 6, 4, 0)))
    }
}

package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The nightly pass ran the journal page, the memory decay and the due reminders inside one try:
 * a failed page (model error, one unreadable chat) also skipped decay and reminders that night.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NightlyStepsTest {

    @Test
    fun `a failed step does not stop the steps after it`() = runBlocking {
        val ran = mutableListOf<String>()
        val failed = runNightlySteps(
            listOf(
                "page" to { ran += "page"; error("model unreachable") },
                "decay" to { ran += "decay" },
                "reminders" to { ran += "reminders" },
            ),
        )
        assertEquals(listOf("page", "decay", "reminders"), ran)
        assertEquals(listOf("page"), failed)
    }

    @Test
    fun `cancellation still stops the pass`() {
        val ran = mutableListOf<String>()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runNightlySteps(
                    listOf(
                        "page" to { throw CancellationException("stopped") },
                        "decay" to { ran += "decay" },
                    ),
                )
            }
        }
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `missed days get their page on the next night, up to three back`() {
        // Offline at 03:30 (or the model down) meant that day was never written: the next night
        // only ever looked at its own yesterday.
        val today = java.time.LocalDate.of(2026, 11, 7)
        assertEquals(listOf("2026-11-04", "2026-11-05", "2026-11-06"), pageDatesToWrite(today, written = emptySet()))
        assertEquals(listOf("2026-11-05"), pageDatesToWrite(today, written = setOf("2026-11-04", "2026-11-06")))
        assertEquals(emptyList<String>(), pageDatesToWrite(today, written = setOf("2026-11-04", "2026-11-05", "2026-11-06")))
    }
}

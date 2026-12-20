package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorCategory
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorCheck
import me.rerere.rikkahub.ui.pages.setting.doctor.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9b fix round 4 (N-4): Telegram's /doctor says of a check still running that "the answer shows here
 * when the check ends", and waits for it at most a few minutes. Past that cap it used to end without a
 * word, so the row's promise went untrue; it now says the answer will not come and to ask again.
 */
class TelegramDoctorFollowUpTest {

    private fun row(awaits: CompletableDeferred<Any?>?) =
        DoctorCheck("db.integrity", DoctorCategory.Database, "Integrity", "Still checking after 5 s", Severity.INFO, awaits = awaits)

    @Test
    fun `a check still running past the wait is told to be asked for again`() = runBlocking {
        var ranAgain = false

        val lines = doctorFollowUps(listOf(row(CompletableDeferred())), waitMs = 50L) {
            ranAgain = true
            null
        }

        assertEquals(1, lines.size)
        assertTrue(lines.single(), lines.single().startsWith("🩺 Integrity: still checking") && "/doctor again" in lines.single())
        assertTrue("nothing ran again for an answer that never came", !ranAgain)
    }

    @Test
    fun `a check that lands in time brings its own answer, and a run with none waiting says nothing`() = runBlocking {
        val answer = CompletableDeferred<Any?>().apply { complete("ok") }

        val lines = doctorFollowUps(listOf(row(answer)), waitMs = 5_000L) {
            listOf(DoctorCheck("db.integrity", DoctorCategory.Database, "Integrity", "ok (checked 0 min ago)", Severity.OK))
        }

        assertEquals(listOf("🩺 Integrity: ok (checked 0 min ago)"), lines)
        assertEquals(emptyList<String>(), doctorFollowUps(listOf(row(null)), waitMs = 50L) { error("nothing waits") })
    }
}

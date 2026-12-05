package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the model is told about one Termux run: the end of long output, and each failure's real cause. */
class TermuxRunPayloadTest {

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    @Test
    fun `an error on the last line of a long output survives the cut`() {
        val log = (1..2_000).joinToString("\n") { "compiling unit $it" } + "\nerror: undefined reference to foo"
        val p = termuxRunPayload(
            CaptureResult.Success(stdout = "", stderr = log, exitCode = 2),
            jobId = "ex_1", tracked = true, background = false, timeoutMs = 60_000, durationMs = 5,
            maxOut = 8_000, maxErr = 2_000,
        )
        val stderr = p.str("stderr")!!
        assertTrue(stderr.endsWith("error: undefined reference to foo"))
        assertTrue(stderr.startsWith("compiling unit 1\n"))
        assertTrue(stderr.contains("bytes omitted"))
        assertEquals("ex_1", p.str("job_id"))
    }

    @Test
    fun `short output is passed whole`() {
        val p = termuxRunPayload(
            CaptureResult.Success("hello\n", "", 0), "ex_1", tracked = true, background = false,
            timeoutMs = 60_000, durationMs = 12, maxOut = 8_000, maxErr = 2_000,
        )
        assertEquals("hello\n", p.str("stdout"))
        assertEquals("12", p.str("duration_ms"))
        assertFalse(p.containsKey("job_id"))
    }

    @Test
    fun `what Termux itself dropped is named`() {
        val p = termuxRunPayload(
            CaptureResult.Success("tail", "", 0, stdoutDropped = 40_000), "ex_1", tracked = true,
            background = false, timeoutMs = 60_000, durationMs = 1,
        )
        assertEquals("40000", p.str("termux_dropped_chars"))
    }

    @Test
    fun `a timeout says the command keeps running as a job it can stop`() {
        val p = termuxRunPayload(CaptureResult.Timeout, "ex_9", tracked = true, background = false, timeoutMs = 60_000, durationMs = 60_000)
        assertEquals("ex_9", p.str("job_id"))
        assertEquals("true", p.str("running"))
        assertTrue(p.str("note")!!.contains("exec_job_stop"))
        // A timeout no longer blames allow-external-apps: Termux reports that case itself.
        assertFalse(p.toString().contains("allow-external-apps"))
    }

    @Test
    fun `allow-external-apps off gets its own fix`() {
        val p = termuxRunPayload(CaptureResult.ExternalAppsOff, "ex_1", true, false, 60_000, 1)
        assertEquals("termux_external_apps_off", p.str("error"))
        assertTrue(p.str("recovery")!!.contains("termux-reload-settings"))
    }

    @Test
    fun `Termux's own refusal text is read for its cause`() {
        val termuxText = "com.termux.app.RunCommandService requires `allow-external-apps` property to be set to `true` " +
            "in `~/.termux/termux.properties` file."
        assertEquals(CaptureResult.ExternalAppsOff, classifyTermuxError(1, termuxText))
        assertEquals(CaptureResult.Denied, classifyTermuxError(1, "PermissionDenied"))
        assertEquals(CaptureResult.OtherError("err=2: boom"), classifyTermuxError(2, "boom"))
    }

    @Test
    fun `a smoke test that gets no answer is not blamed on the setting`() {
        assertEquals(TermuxIntegration.VerifyResult.NoAnswer, TermuxIntegration.verifyResultOf(CaptureResult.Timeout))
        assertEquals(
            TermuxIntegration.VerifyResult.AllowExternalAppsMissing,
            TermuxIntegration.verifyResultOf(CaptureResult.ExternalAppsOff),
        )
    }

    @Test
    fun `a background start Android refused gets the battery fix`() {
        val p = termuxRunPayload(
            CaptureResult.OtherError("Not allowed to start service Intent { ... }: app is in background"),
            "ex_1", true, false, 60_000, 1,
        )
        assertEquals("termux_background_start_blocked", p.str("error"))
    }

    @Test
    fun `dropped characters come from Termux's original length`() {
        assertEquals(60, droppedChars("100", "x".repeat(40)))
        assertEquals(0, droppedChars(null, "abc"))
        assertEquals(0, droppedChars("not a number", "abc"))
    }

    @Test
    fun `the head and tail cut never splits a character and names what it left out`() {
        val text = "é".repeat(1_000)
        val cut = cutForModel(text, 400)
        assertTrue(cut.cut)
        assertTrue(cut.text.replace(Regex("\n…\\[\\d+ bytes omitted]…\n"), "").all { it == 'é' })
        assertEquals(text, cutForModel(text, 10_000).text)
    }
}

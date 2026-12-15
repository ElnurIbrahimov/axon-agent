package me.rerere.rikkahub.ui.components.ai

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ten-lens 2026-10-12 (R2 P1-2) - pins the composer's send routing contract:
 *  - the keyboard's Send action submits/enqueues (never stops the running turn);
 *  - the button keeps its deliberate tap-to-stop behavior while a turn runs
 *    (L7-04), with long-press for send-without-answer.
 */
class ChatInputImeSendRoutingTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `ime send routes to send, not to the loading stop branch`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt").readText().replace("\r\n", "\n")
        assertTrue("dedicated IME send entry point", src.contains("fun sendMessageFromIme()"))
        assertTrue(
            "IME path wired to the IME entry point",
            src.contains("onSendMessage = { sendMessageFromIme() }"),
        )
        assertFalse(
            "the IME path must not route through the loading-gated sender",
            src.contains("onSendMessage = { sendMessage() }"),
        )
    }

    @Test
    fun `the button keeps its deliberate stop-when-running behavior`() {
        // Behaviour, not text: the routing the button's sender follows (a tap is Stop while a
        // reply runs, Send otherwise; see SendStopGuardTest for the guard right after a send).
        assertEquals(PrimaryTap.STOP, primaryTapAction(loading = true, msSinceSend = 60_000L))
        assertEquals(PrimaryTap.SEND, primaryTapAction(loading = false, msSinceSend = 60_000L))
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt").readText().replace("\r\n", "\n")
        assertTrue("button uses the shared sender", src.contains("onPrimary = { sendMessage() }"))
    }
}

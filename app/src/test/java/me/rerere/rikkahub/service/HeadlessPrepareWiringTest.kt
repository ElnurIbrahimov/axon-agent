package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol wiring pins: the pre-send repair pass runs hydrated-and-ordered (it used to
 * run before hydration, i.e. as a no-op, for exactly the cold/headless senders it targeted),
 * and the memory-extraction gate is decided at schedule time (headless unmark races).
 */
class HeadlessPrepareWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from " + System.getProperty("user.dir"))
    }

    private fun chatServiceSrc(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")

    private fun auxSrc(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")

    @Test
    fun `prepareHeadlessConversation orders hydrate before the repair passes`() {
        val svc = chatServiceSrc()
        val fn = svc.indexOf("suspend fun prepareHeadlessConversation")
        assertTrue(fn > 0)
        val hydrate = svc.indexOf("ensureHydrated(conversationId)", fn)
        val finish = svc.indexOf("finishInterruptedPendingTools(conversationId)", fn)
        val close = svc.indexOf("closeStaleApprovedToolsBeforeSend(conversationId)", fn)
        assertTrue(hydrate in 1 until finish)
        assertTrue(finish in 1 until close)
    }

    @Test
    fun `sendQueuedMessage delegates its repair pass to prepareHeadlessConversation before the snapshot`() {
        val svc = chatServiceSrc()
        val send = svc.indexOf("private fun sendQueuedMessage")
        val prepare = svc.indexOf("prepareHeadlessConversation(conversationId)", send)
        val snapshot = svc.indexOf("val currentConversation = session.state.value", send)
        assertTrue(prepare in 1 until snapshot)
    }

    @Test
    fun `a turn the app started is not one he is present for while it runs`() {
        // Group M fix round 1, m1: the room standup and every other app-written turn (appOrigin)
        // hold the app-turn mark from the start of their job to its end, so My servers, web_fetch
        // writes and keys stay off (EgressPolicyTest.roomStandupIgnoresMyServers).
        val svc = chatServiceSrc()
        val send = svc.indexOf("private fun sendQueuedMessage")
        val begin = svc.indexOf("if (appTurn) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.beginAppTurn(conversationId)", send)
        val end = svc.indexOf("if (appTurn) me.rerere.rikkahub.data.ai.tools.HeadlessConversations.endAppTurn(conversationId)", send)
        val snapshot = svc.indexOf("val currentConversation = session.state.value", send)
        assertTrue(svc.contains("val appTurn = queued.appOrigin != null"))
        assertTrue(begin in (send + 1) until snapshot)
        assertTrue(end > snapshot)
    }

    @Test
    fun `memory extraction uses the headless flag captured at schedule time`() {
        val svc = chatServiceSrc()
        assertTrue(svc.contains("headlessAtSchedule = extractionHeadless"))
        // I8.2 - the extraction bodies moved to ChatAuxJobController.
        val aux = auxSrc()
        assertTrue(aux.contains("isHeadless = headlessAtSchedule"))
        assertTrue(aux.contains("headlessAtSchedule: Boolean ="))
    }
}

package me.rerere.rikkahub.service

import java.io.File
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOTA plan 11 - per-model panel thread assembly + wiring pins. */
class PanelThreadTest {

    private fun turn(q: String, vararg answers: Pair<String, String?>) =
        ChatService.PanelTurn(q, answers.map { ChatService.PanelAnswer(it.first, it.second, null) })

    private fun texts(messages: List<UIMessage>): List<String> = messages.flatMap { m ->
        m.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
    }

    @Test
    fun `each model gets its own prior qa pairs, failed turns skipped`() {
        val thread = listOf(
            turn("q1", "A" to "a1", "B" to null),
            turn("q2", "A" to "a2", "B" to "b2"),
        )
        val forA = texts(panelMessagesFor(thread, "q3", "A"))
        assertEquals(listOf("q1", "a1", "q2", "a2", "q3"), forA)
        val forB = texts(panelMessagesFor(thread, "q3", "B"))
        // B failed q1, so that pair is omitted entirely.
        assertEquals(listOf("q2", "b2", "q3"), forB)
    }

    @Test
    fun `turn cap keeps the newest turns only`() {
        val thread = (1..8).map { turn("q$it", "A" to "a$it") }
        val out = texts(panelMessagesFor(thread, "final", "A"))
        assertEquals("q3", out.first()) // turns 1 and 2 dropped (cap 6)
        assertEquals("final", out.last())
        assertEquals(6 * 2 + 1, out.size)
    }

    @Test
    fun `char budget drops old turns first`() {
        val big = "x".repeat(4_000)
        val thread = listOf(
            turn("old", "A" to big),
            turn("new", "A" to "small"),
        )
        val out = texts(panelMessagesFor(thread, "final", "A", maxTurns = 6, maxChars = 3_000))
        // big turn costs 4_003 > budget 3_000 - the small turn is the only one that fits.
        assertEquals(listOf("new", "small"), out.dropLast(1))
        assertEquals("final", out.last())
    }

    @Test
    fun `service and ui are wired`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) break
            dir = dir.parentFile
        }
        val service = File(dir, "app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("data class PanelTurn(val question: String"))
        assertTrue(service.contains("internal fun panelMessagesFor("))
        // I8.3 - the askPanel bodies moved to ChatConversationMutationController.
        val mutations = File(dir, "app/src/main/java/me/rerere/rikkahub/service/chat/ChatConversationMutationController.kt").readText().replace("\r\n", "\n")
        assertTrue(mutations.contains("thread.takeLast(PANEL_THREAD_MAX_TURNS)"))
        val vm = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun panelFollowUp(prompt: String)"))
        assertTrue(vm.contains("chatService.askPanel(thread = current.turns"))
        val page = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("onFollowUp = { vm.panelFollowUp(it) }"))
        val sheet = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/pages/chat/PanelSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("onFollowUp: (String) -> Unit"))
        assertTrue(sheet.contains("HugeIcons.ArrowUp02"))
        for (locale in listOf("values", "values-zh")) {
            val strings = File(dir, "app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf("chat_panel_follow_up", "chat_panel_send")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}

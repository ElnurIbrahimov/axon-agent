package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7.3 - /model and /ratelimit mutate GLOBAL assistant settings, reachable from any
 * whitelisted chat. They now require an explicit "confirm" token before applying.
 * [splitTelegramConfirm] pins the parsing; source scans pin that both handlers gate
 * BEFORE their settingsStore.update call.
 */
class TelegramCommandConfirmTest {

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
    fun `bot commands act on the bot chat's assistant, not the app's current one`() {
        // /status, /model and /ratelimit read the app's current assistant: a bot chat started
        // with "Researcher" while the app showed "Coder" reported and changed Coder's model.
        val coder = me.rerere.rikkahub.data.model.Assistant(name = "Coder")
        val researcher = me.rerere.rikkahub.data.model.Assistant(name = "Researcher")
        val writer = me.rerere.rikkahub.data.model.Assistant(name = "Writer")
        val settings = me.rerere.rikkahub.data.datastore.Settings(assistantId = coder.id, assistants = listOf(coder, researcher, writer))

        assertEquals("the chat's conversation wins", researcher.id, telegramAssistantFor(settings, researcher.id, writer.id).id)
        assertEquals("then the bot's configured assistant", writer.id, telegramAssistantFor(settings, null, writer.id).id)
        assertEquals("a deleted assistant falls through", writer.id, telegramAssistantFor(settings, kotlin.uuid.Uuid.random(), writer.id).id)
        assertEquals("last, the app's current one", coder.id, telegramAssistantFor(settings, null, null).id)
    }

    @Test
    fun `splitTelegramConfirm parses the confirm token`() {
        assertEquals(true to "gpt-x", splitTelegramConfirm("confirm gpt-x"))
        assertEquals(true to "gpt-x", splitTelegramConfirm("CONFIRM gpt-x"))
        assertEquals(true to "gpt-x", splitTelegramConfirm("  confirm   gpt-x  ".trim()))
        assertEquals(true to "", splitTelegramConfirm("confirm"))
        assertEquals(false to "gpt-x", splitTelegramConfirm("gpt-x"))
        assertEquals(false to "", splitTelegramConfirm(""))
        // A model literally named "confirmy" must NOT be swallowed as confirmed.
        assertEquals(false to "confirmy", splitTelegramConfirm("confirmy"))
    }

    @Test
    fun `model command gates before mutating`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/service/TelegramCommandHandlers.kt").readText().replace("\r\n", "\n")
        val fnStart = src.indexOf("fun TelegramBotService.handleModelCommand")
        val gate = src.indexOf("val (modelConfirmed, modelArg) = splitTelegramConfirm(arg)")
        val update = src.indexOf("settings.withAssistantModel(assistant.id, model.id)")
        assertTrue("gate present", fnStart >= 0 && gate > fnStart)
        assertTrue("mutation present", update > gate)
        assertTrue("refusal copy present", src.contains("/model confirm "))
    }

    @Test
    fun `ratelimit command gates before mutating`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/service/TelegramCommandHandlers.kt").readText().replace("\r\n", "\n")
        val fnStart = src.indexOf("fun TelegramBotService.handleRateLimitCommand")
        val gate = src.indexOf("val (limitConfirmed, limitArg) = splitTelegramConfirm(arg)")
        val update = src.indexOf("it.copy(maxTokens = newCap)")
        assertTrue("gate present", fnStart >= 0 && gate > fnStart)
        assertTrue("mutation present", update > gate)
        assertTrue("refusal copy present", src.contains("/ratelimit confirm "))
    }
}

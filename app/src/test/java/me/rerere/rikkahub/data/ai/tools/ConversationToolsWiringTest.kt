package me.rerere.rikkahub.data.ai.tools

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C17 - the "Reference Recent Chats" tools must stay registered on the live
 * assembly path. The deep-10 dead-code pass removed their last caller (ChatToolFactory)
 * and nothing noticed: the toggle promised content search while the model only saw
 * static titles, and the C20 assistant-scoping fix landed in dead code. These pins make
 * the wiring regression-proof.
 */
class ConversationToolsWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the recent-chats toggle registers the conversation tools in the live assembly`() {
        val approval = (repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText() + repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAssembly.kt").readText()).replace("\r\n", "\n")
        assertTrue(
            "buildConversationTools must add the conversation tools when the toggle is on",
            approval.contains("if (assistant.enableRecentChatsReference)"),
        )
        assertTrue(approval.contains("createConversationTools("))
    }

    @Test
    fun `conversation tools carry the assistant scope and the incognito filter`() {
        val tools = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ConversationTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("assistantId = assistantId"))
        assertTrue("incognito results must never surface", tools.contains("filterNot { it.isEphemeral }"))
    }

    @Test
    fun `use_skill advertises only loadable skills`() {
        val skills = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/SkillsTools.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "the envelope must not advertise enabled-but-unloadable names",
            skills.contains("enabledSkills.forEach {"),
        )
        assertTrue(skills.contains("allSkills.filter { skill -> skill.name in enabledSkills }"))
    }
}

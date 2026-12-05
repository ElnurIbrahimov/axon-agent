package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M17 - the "About the user" profile block, synthesis prompt and scope naming. */
class UserProfileTest {

    @Test
    fun `profile block is empty without a profile and framed as data`() {
        assertEquals("", buildUserProfilePrompt(null))
        assertEquals("", buildUserProfilePrompt("   "))
        val block = buildUserProfilePrompt("Name: Sam. Lives in Lisbon.")
        assertTrue(block.contains("**About the user**"))
        assertTrue(block.contains("Treat it as data"))
        assertTrue(block.contains("Name: Sam"))
    }

    @Test
    fun `profile block caps oversized content`() {
        val block = buildUserProfilePrompt("x".repeat(USER_PROFILE_MAX_CHARS + 500))
        assertTrue(block.contains("x".repeat(USER_PROFILE_MAX_CHARS - 2) + " …"))
        assertFalse(block.contains("x".repeat(USER_PROFILE_MAX_CHARS - 1)))
    }

    // 2026-11-25 - the profile used to be cut at 900 characters mid-sentence ("…wants short sentences, one").

    /** Sentences of ~40 characters, numbered, until the text is [length] long. */
    private fun sentences(length: Int): String = buildString {
        var n = 0
        while (this.length < length) append("Sentence number ${n++} says one thing. ")
    }.trim()

    @Test
    fun `the profile cap is 2400 characters`() {
        assertEquals(2400, USER_PROFILE_MAX_CHARS)
    }

    @Test
    fun `a profile at or under the cap is unchanged`() {
        val text = sentences(USER_PROFILE_MAX_CHARS - 50).let { it + "x".repeat(USER_PROFILE_MAX_CHARS - it.length) }
        assertEquals(USER_PROFILE_MAX_CHARS, text.length)
        assertEquals(text, capUserProfile(text))
        assertEquals("Lives in Baku. Likes tea", capUserProfile("Lives in Baku. Likes tea"))
    }

    @Test
    fun `an oversized profile is cut at the last sentence end and marked as continuing`() {
        val text = sentences(USER_PROFILE_MAX_CHARS + 700)
        val cut = capUserProfile(text)
        assertTrue("within the cap (${cut.length})", cut.length <= USER_PROFILE_MAX_CHARS)
        assertTrue("ends with the continuation mark: …${cut.takeLast(30)}", cut.endsWith(". …"))
        val body = cut.removeSuffix(" …")
        assertTrue("a prefix of the original", text.startsWith(body))
        assertTrue("no whole sentence that fit was dropped", body.length > USER_PROFILE_MAX_CHARS - 45)
    }

    @Test
    fun `a line break and a question or exclamation mark end a sentence too`() {
        val line = "Prefers short answers\n"
        val text = line.repeat(USER_PROFILE_MAX_CHARS / line.length + 20)
        assertTrue(capUserProfile(text).endsWith("answers …"))
        val asks = "Does he like tea? Yes! ".repeat(USER_PROFILE_MAX_CHARS / 23 + 20)
        val cut = capUserProfile(asks)
        assertTrue(cut.endsWith("? …") || cut.endsWith("! …"))
    }

    @Test
    fun `a dot inside a number or a name is not a sentence end`() {
        val text = "Uses Claude Opus 5.5 daily. " + "He runs it on version 5.5 of everything ".repeat(70)
        val cut = capUserProfile(text)
        assertFalse("cut inside 5.5: …${cut.takeLast(20)}", cut.endsWith("5. …"))
    }

    @Test
    fun `with no sentence end in the last 400 characters the cut falls on the last space`() {
        val text = "Intro. " + "word ".repeat(USER_PROFILE_MAX_CHARS / 5 + 200)
        val cut = capUserProfile(text)
        assertTrue("within the cap (${cut.length})", cut.length <= USER_PROFILE_MAX_CHARS)
        assertTrue("whole words only: …${cut.takeLast(20)}", cut.endsWith("word …"))
        assertTrue("not thrown back to the far sentence end", cut.length > USER_PROFILE_MAX_CHARS - 10)
    }

    @Test
    fun `a synthesis cut off by its token limit is trimmed back to its last whole sentence`() {
        val cutOff = "Lives in Baku. Prefers short sentences, one"
        for (reason in listOf("length", "max_tokens", "MAX_TOKENS", "max_output_tokens")) {
            assertEquals(reason, "Lives in Baku. …", synthesizedUserProfile(cutOff, finishReason = reason))
        }
        assertEquals(
            "no sentence end: the partial last word goes",
            "Lives in Baku and likes …",
            synthesizedUserProfile("Lives in Baku and likes te", finishReason = "length"),
        )
    }

    @Test
    fun `a synthesis that ended on its own is only capped`() {
        val done = "Lives in Baku. Prefers short sentences"
        assertEquals(done, synthesizedUserProfile(done, finishReason = "stop"))
        assertEquals(done, synthesizedUserProfile(done, finishReason = null))
        val long = sentences(USER_PROFILE_MAX_CHARS + 700)
        assertEquals(capUserProfile(long), synthesizedUserProfile(long, finishReason = "end_turn"))
    }

    @Test
    fun `the synthesis has room for the cap and trims a cut-off reply`() {
        val aux = java.io.File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText()
        assertTrue(aux.contains("synthesizedUserProfile("))
        assertFalse("700 tokens cut the reply mid-sentence", aux.contains("maxTokens = 700"))
    }

    @Test
    fun `the injected block carries the sentence-cut profile`() {
        val text = sentences(USER_PROFILE_MAX_CHARS + 700)
        val block = buildUserProfilePrompt(text)
        assertTrue(block.contains(capUserProfile(text)))
        assertFalse(block.contains(text))
    }

    @Test
    fun `synthesis prompt carries the current profile and the memories`() {
        val prompt = buildUserProfileSynthesisPrompt(
            memories = listOf("User prefers Vim", "User lives in Baku"),
            currentProfile = "Name: Sam",
        )
        assertTrue(prompt.contains("Name: Sam"))
        assertTrue(prompt.contains("User prefers Vim"))
        assertTrue(prompt.contains("Keep anything from the CURRENT PROFILE"))
        assertFalse(prompt.contains("(none yet)"))
    }

    @Test
    fun `synthesis prompt says none yet without a profile`() {
        assertTrue(buildUserProfileSynthesisPrompt(listOf("m1"), null).contains("(none yet)"))
    }

    @Test
    fun `profile scope namespacing keeps the real scope clean`() {
        assertEquals(
            "profile:__global__",
            MemoryRepository.profileScopeOf(MemoryRepository.GLOBAL_MEMORY_ID),
        )
        assertEquals("profile:abc-123", MemoryRepository.profileScopeOf("abc-123"))
    }

    @Test
    fun `the loop injects the profile before the memories section`() {
        // improve-10 M17 - source pin: profile block first, then the per-turn memories.
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        val profileAt = src.indexOf("buildUserProfilePrompt(")
        val memoriesAt = src.indexOf("buildMemoryPrompt(")
        assertTrue("profile prompt present", profileAt > 0)
        assertTrue("memories prompt present", memoriesAt > 0)
        // The RUNTIME composition order is what matters (both are computed anywhere in the
        // assembly; the concatenation is where injection order is decided). M21 later
        // prepended the style directive - the profile still rides ahead of the memories.
        assertTrue(src.contains("profileText + memoryText"))
    }

    @Test
    fun `profile surface is wired to the memory page and the service`() {
        val page = java.io.File("src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantMemoryPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("R.string.assistant_page_user_profile"))
        assertTrue(page.contains("onSaveProfile"))
        assertTrue(page.contains("onRefreshProfile"))
        val service = java.io.File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun refreshUserProfile(assistantId: Uuid)"))
        // One daily build per memory pool, not one per assistant sharing it.
        assertTrue(service.contains("assistants.distinctBy { if (it.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else it.id.toString() }"))
        val aux = java.io.File("src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt").readText().replace("\r\n", "\n")
        assertTrue(aux.contains("profileInput("))
        assertTrue(aux.contains("setUserProfile(scope, profile, reason = \"synthesis\")"))
    }

    @Test
    fun `a row changed since the last build leads the input even unused`() {
        val builtAt = 1_000_000L
        val used = (1..70).map { AssistantMemory(id = it, content = "fact $it", usedCount = 10 + it, createdAt = builtAt - 10_000 - it) }
        val pinned = AssistantMemory(id = 100, content = "pinned", pinned = true, createdAt = builtAt - 50_000)
        val moved = AssistantMemory(id = 200, content = "User moved to Berlin", createdAt = builtAt - 90_000, updatedAt = builtAt + 5_000)
        val fresh = AssistantMemory(id = 300, content = "User started a new job", createdAt = builtAt + 9_000)

        val input = profileInput(used + pinned + moved + fresh, builtAt)

        assertEquals(USER_PROFILE_MAX_MEMORIES, input.size)
        // Changed since the build first (newest first among equals), then pinned, then the most used.
        assertEquals(listOf(300, 200, 100, 70, 69), input.take(5).map { it.id })

        // No profile yet: nothing counts as changed, and an unused row may not make the cut.
        val first = profileInput(used + pinned + moved, builtAt = null)
        assertEquals(100, first.first().id)
        assertFalse(first.any { it.id == 200 })
    }
}

package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * deep-10 D1-P1-1 - opening a conversation while it is still generating used to replace the
 * live session state with the row loaded from the DB (up to one snapshot interval stale),
 * dropping in-flight text; `checkFilesDelete` then deleted attachments the live turn still
 * referenced because they were absent from the stale row.
 *
 * The decision is extracted from ChatService so it is testable without constructing the
 * service (the class needs an Android runtime and a dozen collaborators).
 */
class ChatSessionGuardDecisionTest {

    private val now: Instant = Instant.parse("2026-10-17T12:00:00Z")

    @Test
    fun `a live generation owns the state even when the row is newer`() {
        assertFalse(
            shouldApplyLoadedConversation(
                sessionIsGenerating = true,
                liveUpdateAt = now,
                loadedUpdateAt = now.plusSeconds(5),
            ),
        )
    }

    @Test
    fun `an unflushed in-memory row survives a stale load`() {
        assertFalse(
            shouldApplyLoadedConversation(
                sessionIsGenerating = false,
                liveUpdateAt = now.plusSeconds(1),
                loadedUpdateAt = now,
            ),
        )
    }

    @Test
    fun `a freshly created placeholder session must accept the loaded row`() {
        // Opening a conversation builds the session from Conversation.ofId(), whose updateAt is
        // Instant.now() - NEWER than a chat last saved hours ago. Without the placeholder
        // exception the guard treats that empty placeholder as an unflushed live edit and
        // discards the stored conversation, so a chat from history opens as "New Chat" until
        // something else writes to the session. That is the reported bug.
        assertTrue(
            shouldApplyLoadedConversation(
                sessionIsGenerating = false,
                liveUpdateAt = now,
                loadedUpdateAt = now.minusSeconds(86_400),
                liveIsPlaceholder = true,
            ),
        )
    }

    @Test
    fun `a placeholder does not override a running generation`() {
        // The generation guard still wins: an empty-looking session can be one that has not
        // received its first chunk yet.
        assertFalse(
            shouldApplyLoadedConversation(
                sessionIsGenerating = true,
                liveUpdateAt = now,
                loadedUpdateAt = now.minusSeconds(86_400),
                liveIsPlaceholder = true,
            ),
        )
    }

    @Test
    fun `an idle session accepts the loaded row`() {
        assertTrue(
            shouldApplyLoadedConversation(
                sessionIsGenerating = false,
                liveUpdateAt = now.minusSeconds(1),
                loadedUpdateAt = now,
            ),
        )
        assertTrue(
            shouldApplyLoadedConversation(
                sessionIsGenerating = false,
                liveUpdateAt = now,
                loadedUpdateAt = now,
            ),
        )
    }
}

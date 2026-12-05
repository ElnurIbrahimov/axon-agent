package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.chat.DraftsState
import me.rerere.rikkahub.data.chat.decodeDraftParts
import me.rerere.rikkahub.data.chat.encodeDraftParts
import me.rerere.rikkahub.data.chat.upsertDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A removed attachment can be brought back, and a draft keeps its attachments. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentKeepTest {

    @Test
    fun `a removed attachment's file goes only after the undo window`() = runTest {
        val deleted = mutableListOf<String>()
        val pending = PendingAttachmentDeletes(this, delayMs = 6_000L) { deleted += it }
        pending.schedule("file:///chat/a.png")
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(deleted.isEmpty())
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(listOf("file:///chat/a.png"), deleted)
    }

    @Test
    fun `undo keeps the file`() = runTest {
        val deleted = mutableListOf<String>()
        val pending = PendingAttachmentDeletes(this, delayMs = 6_000L) { deleted += it }
        pending.schedule("file:///chat/a.png")
        assertTrue(pending.undo("file:///chat/a.png"))
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `a draft with only an attachment is kept, and its attachment survives a round trip`() {
        val image = UIMessagePart.Image(url = "file:///chat/a.png")
        val state = upsertDraft(DraftsState(), "c1", text = "", nowMs = 1L, parts = encodeDraftParts(listOf(image)))
        val entry = state.drafts.getValue("c1")
        assertEquals(listOf(image), decodeDraftParts(entry.parts))
    }

    @Test
    fun `an empty draft with no attachments is removed`() {
        val kept = upsertDraft(DraftsState(), "c1", text = "hi", nowMs = 1L)
        assertTrue(upsertDraft(kept, "c1", text = "", nowMs = 2L).drafts.isEmpty())
    }
}

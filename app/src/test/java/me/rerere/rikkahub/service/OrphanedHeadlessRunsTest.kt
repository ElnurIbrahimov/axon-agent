package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.5 - interrupted background runs are kept + renamed + TTL-deleted
 * instead of being destroyed by the startup sweep (which also broke the completion
 * notification's deep link).
 */
class OrphanedHeadlessRunsTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `entries round-trip and keep the newest timestamp per id`() {
        val encoded = encodeOrphanedRuns(
            mapOf(
                "11111111-1111-1111-1111-111111111111" to 1_000L,
                "22222222-2222-2222-2222-222222222222" to 2_000L,
            ),
        )
        val decoded = decodeOrphanedRuns(encoded)
        assertEquals(2, decoded.size)
        assertEquals(1_000L, decoded["11111111-1111-1111-1111-111111111111"])

        // Duplicate ids keep the newest mark so a re-marked run never expires early.
        val duplicate = decodeOrphanedRuns(
            "id-a|100,id-a|900,id-b|50",
        )
        assertEquals(900L, duplicate["id-a"])
        assertEquals(50L, duplicate["id-b"])
    }

    @Test
    fun `malformed entries fail closed instead of crashing the sweep`() {
        assertTrue(decodeOrphanedRuns(null).isEmpty())
        assertTrue(decodeOrphanedRuns("").isEmpty())
        assertTrue(decodeOrphanedRuns("garbage").isEmpty())
        assertTrue(decodeOrphanedRuns("|123").isEmpty())
        assertTrue(decodeOrphanedRuns("id|not-a-number").isEmpty())
        assertEquals(mapOf("good" to 5L), decodeOrphanedRuns("bad,good|5,also-bad|"))
    }

    @Test
    fun `the ttl is seven days`() {
        assertEquals(7L * 24 * 60 * 60 * 1000, OrphanedHeadlessRuns.DEFAULT_TTL_MS)
    }

    @Test
    fun `the startup sweep keeps and renames instead of deleting`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        val sweep = app.substringAfter("private fun sweepOrphanHeadlessConversations()")
            .substringBefore("private fun notifyInterruptedBackgroundRuns(")
        assertTrue("expired runs are the only ones deleted", sweep.contains("OrphanedHeadlessRuns.pruneExpired()"))
        assertTrue("this boot's leftovers are recorded", sweep.contains("OrphanedHeadlessRuns.mark(id)"))
        assertTrue(
            "the conversation is renamed, not deleted",
            sweep.contains("INTERRUPTED_TITLE_PREFIX") && sweep.contains("chatService.renameConversation("),
        )
        assertTrue("the user is told", sweep.contains("notifyInterruptedBackgroundRuns(kept)"))
        assertTrue("headless marks are still cleared", sweep.contains("HeadlessConversations.unmark(id)"))

        val notify = app.substringAfter("private fun notifyInterruptedBackgroundRuns(")
            .substringBefore("private fun incrementLaunchCount()")
        assertTrue("the notification opens the run center", notify.contains("ACTION_OPEN_RUNS"))
        assertTrue(notify.contains("headless_orphan_notification_title"))
        assertTrue(notify.contains("headless_orphan_notification_body"))

        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        assertTrue(en.contains("name=\"headless_orphan_notification_title\""))
        assertTrue(zh.contains("name=\"headless_orphan_notification_title\""))
        assertTrue(en.contains("<plurals name=\"headless_orphan_notification_body\">"))
        assertTrue(zh.contains("<plurals name=\"headless_orphan_notification_body\">"))
    }

    private val day = 24L * 60 * 60 * 1000
    private val telegramChat = kotlin.uuid.Uuid.parse("33333333-3333-3333-3333-333333333333")
    private val throwaway = kotlin.uuid.Uuid.parse("44444444-4444-4444-4444-444444444444")
    private val usedAgain = kotlin.uuid.Uuid.parse("55555555-5555-5555-5555-555555555555")
    private val gone = kotlin.uuid.Uuid.parse("66666666-6666-6666-6666-666666666666")

    @Test
    fun `the owner's telegram chat, a chat used again and a missing one lose their marks`() = kotlinx.coroutines.runBlocking {
        val markedAt = 1_000_000L
        val views = mapOf(
            telegramChat to OrphanMarkView(true, false, isOwnerChannel = true, updatedAtMs = markedAt, title = "[Interrupted] Telegram"),
            throwaway to OrphanMarkView(true, false, isOwnerChannel = false, updatedAtMs = markedAt - 10, title = "[Interrupted] Daily brief"),
            usedAgain to OrphanMarkView(true, false, isOwnerChannel = false, updatedAtMs = markedAt + 2 * day, title = "[Interrupted] Notes"),
            gone to OrphanMarkView(false, false, false, 0L, ""),
        )
        val cleared = mutableListOf<kotlin.uuid.Uuid>()
        val renamed = mutableMapOf<kotlin.uuid.Uuid, String>()

        val released = releaseStaleOrphanMarks(
            marks = views.keys.associate { it.toString() to markedAt },
            titlePrefix = "[Interrupted]",
            view = { views.getValue(it) },
            clear = { cleared += it },
            rename = { id, title -> renamed[id] = title },
        )

        assertEquals(setOf(telegramChat, usedAgain, gone), released.toSet())
        assertEquals(released.toSet(), cleared.toSet())
        // The throwaway run keeps counting down to its delete.
        assertTrue(throwaway !in cleared)
        // A kept chat gets its title back; a missing one is never renamed.
        assertEquals("Telegram", renamed[telegramChat])
        assertEquals("Notes", renamed[usedAgain])
        assertTrue(gone !in renamed)
    }

    @Test
    fun `the sweep's own rename right before the mark is not mistaken for use`() {
        val markedAt = 1_000_000L
        val renamedJustBefore = OrphanMarkView(true, false, false, updatedAtMs = markedAt - 1, title = "")
        val renamedJustAfter = OrphanMarkView(true, false, false, updatedAtMs = markedAt + 1_000, title = "")
        assertTrue(!isStaleOrphanMark(renamedJustBefore, markedAt))
        assertTrue(!isStaleOrphanMark(renamedJustAfter, markedAt))
        assertTrue(isStaleOrphanMark(renamedJustAfter.copy(updatedAtMs = markedAt + ORPHAN_REUSE_SLACK_MS + 1), markedAt))
    }

    @Test
    fun `clear forgets a mark once`() {
        OrphanedHeadlessRuns.clearForTest()
        OrphanedHeadlessRuns.mark(throwaway, nowMs = 5L)
        assertTrue(OrphanedHeadlessRuns.clear(throwaway))
        assertTrue(!OrphanedHeadlessRuns.clear(throwaway))
        assertTrue(throwaway.toString() !in OrphanedHeadlessRuns.all())
    }

    @Test
    fun `the old unconditional delete is gone`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        val sweep = app.substringAfter("private fun sweepOrphanHeadlessConversations()")
            .substringBefore("private fun notifyInterruptedBackgroundRuns(")
        assertTrue(
            "the sweep must delete only TTL-expired runs, never every restored orphan",
            !sweep.contains("sweepOrphanHeadlessConversations: deleting orphan conv"),
        )
    }

    @Test
    fun `a chat holding earlier runs is never queued for the delete`() {
        fun m(role: me.rerere.ai.core.MessageRole, text: String = "x") = me.rerere.ai.ui.UIMessage(
            role = role,
            parts = listOf(me.rerere.ai.ui.UIMessagePart.Text(text)),
        )
        val user = me.rerere.ai.core.MessageRole.USER
        val assistant = me.rerere.ai.core.MessageRole.ASSISTANT
        val system = me.rerere.ai.core.MessageRole.SYSTEM
        // A throwaway run: one prompt, its (partial) reply.
        assertEquals(false, holdsMoreThanOneRun(listOf(m(user), m(assistant))))
        assertEquals(false, holdsMoreThanOneRun(listOf(m(system), m(user))))
        assertEquals(false, holdsMoreThanOneRun(emptyList()))
        // The Daily brief's one chat: earlier briefs on top, or several prompt turns.
        assertEquals(true, holdsMoreThanOneRun(listOf(m(assistant), m(user), m(assistant))))
        assertEquals(true, holdsMoreThanOneRun(listOf(m(user), m(assistant), m(user))))

        val sweep = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText()
        assertTrue(sweep.contains("!me.rerere.rikkahub.service.holdsMoreThanOneRun(conv.currentMessages)"))
    }
}

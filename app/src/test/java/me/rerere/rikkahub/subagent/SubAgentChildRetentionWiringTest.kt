package me.rerere.rikkahub.subagent

import android.app.Application
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * The nightly pass on the real ChatService and database (the chat engine rig): an old finished
 * child chat goes through the service's delete; pinned, locked, fresh and still-running child chats
 * and the owner's own chats stay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubAgentChildRetentionWiringTest {

    private var rig: ChatEngineRig? = null
    private val day = 24L * 60 * 60 * 1000
    private val assistantId = Uuid.random()

    @After
    fun tearDown() {
        rig?.close()
        LockedChats.replace(emptySet())
    }

    private fun chat(title: String, ageDays: Long, now: Long, pinned: Boolean = false) = Conversation(
        assistantId = assistantId,
        title = title,
        messageNodes = emptyList(),
        isPinned = pinned,
        createAt = Instant.ofEpochMilli(now - ageDays * day),
        updateAt = Instant.ofEpochMilli(now - ageDays * day),
    )

    @Test
    fun `old finished child chats are deleted through the service and the rest stay`() {
        val rig = ChatEngineRig().also { rig = it }
        val now = System.currentTimeMillis()
        val old = chat("[Sub-agent] Scout", 20, now)
        val fresh = chat("[Sub-agent] Writer", 2, now)
        val pinned = chat("[Sub-agent] Keeper", 30, now, pinned = true)
        val locked = chat("[Sub-agent] Private", 30, now)
        val running = chat("[Sub-agent] Critic", 30, now)
        val mine = chat("Trip plan", 90, now)
        val all = listOf(old, fresh, pinned, locked, running, mine)
        rig.drive { all.forEach { rig.repo.insertConversation(it, updateSearchIndex = false) } }
        LockedChats.replace(setOf(locked.id.toString()))
        val registry = rig.koin.get<SubAgentRegistry>()
        registry.addPending(
            SubAgentRun(
                id = "run-1", parentChatId = Uuid.random().toString(), parentAssistantId = assistantId.toString(),
                label = "Critic", task = "check", modelId = null, tools = null, runInBackground = true,
                timeoutSeconds = 300, maxTrips = 12, status = SubAgentStatus.RUNNING, startedAtMs = now,
                childConversationId = running.id.toString(),
            ),
        )

        val deleted = rig.drive { pruneFinishedSubAgentChats(rig.repo, rig.service, registry, nowMs = now) }

        assertEquals(1, deleted)
        assertNull("the old finished child chat goes", rig.persisted(old.id))
        listOf(fresh, pinned, locked, running, mine).forEach {
            assertNotNull("${it.title} must stay", rig.persisted(it.id))
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

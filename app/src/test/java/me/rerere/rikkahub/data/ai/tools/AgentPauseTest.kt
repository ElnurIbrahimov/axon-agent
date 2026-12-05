package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.local.AgentPause
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** P6 - the owner's own tap pauses the agent; the agent's own clicks never do. */
class AgentPauseTest {

    @Before
    fun setUp() = AgentPause.reset()

    @After
    fun tearDown() = AgentPause.reset()

    @Test
    fun `a click during the agent's own action is the agent's, one after it settles is the owner's`() {
        AgentPause.beginAction()
        AgentPause.onViewClicked("com.whatsapp", nowMs = 1_000, agentWorking = true, ownPackagePrefix = "excp.rikkahub")
        assertNull(AgentPause.paused.value)
        AgentPause.endAction(nowMs = 1_100)
        AgentPause.onViewClicked("com.whatsapp", nowMs = 1_200, agentWorking = true, ownPackagePrefix = "excp.rikkahub")
        assertNull("a late event of the same action", AgentPause.paused.value)
        AgentPause.onViewClicked("com.whatsapp", nowMs = 5_000, agentWorking = true, ownPackagePrefix = "excp.rikkahub")
        assertEquals(AgentPause.OWNER_TOUCH, AgentPause.paused.value)
    }

    @Test
    fun `nothing pauses when no agent works, and the pill's own buttons never count`() {
        AgentPause.onViewClicked("com.whatsapp", nowMs = 9_000, agentWorking = false, ownPackagePrefix = "excp.rikkahub")
        AgentPause.onViewClicked("excp.rikkahub.debug", nowMs = 9_000, agentWorking = true, ownPackagePrefix = "excp.rikkahub")
        assertFalse(AgentPause.isPaused)
    }

    @Test
    fun `a paused agent waits for resume, and gives up after the wait`() = runBlocking {
        AgentPause.pause(AgentPause.OWNER_BUTTON)
        val waiting = async { AgentPause.awaitResumed(timeoutMs = 5_000) }
        delay(50)
        AgentPause.resume()
        assertTrue(waiting.await())
        AgentPause.pause(AgentPause.OWNER_TOUCH)
        assertFalse(AgentPause.awaitResumed(timeoutMs = 50))
    }
}

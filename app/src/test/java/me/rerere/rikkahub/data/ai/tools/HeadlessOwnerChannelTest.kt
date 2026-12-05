package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R3.11: the Telegram chat is the owner's channel, not a throwaway run. Its headless mark used to
 * be swept at startup like a cron run that died, so the chat was renamed "[Interrupted]" and
 * deleted a week later.
 */
class HeadlessOwnerChannelTest {

    @Test
    fun `the startup sweep leaves the owner's channels alone`() {
        val cronRun = Uuid.random()
        val subAgentRun = Uuid.random()
        val telegram = Uuid.random()
        val swept = sweepCandidates(
            headless = setOf(cronRun, subAgentRun, telegram),
            autoApprove = setOf(cronRun, subAgentRun),
            ownerChannels = setOf(telegram),
        )
        assertEquals(setOf(cronRun, subAgentRun), swept)
    }
}

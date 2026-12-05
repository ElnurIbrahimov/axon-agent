package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Group M re-review 3, N12: a call parked before the presence stamp existed resumes by the legacy
 * rule. Its chat bound to a Telegram chat that is not his own private chat with the bot (or a
 * lookup that fails) resumes not present; his own chat or no binding resumes present.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnPresenceLegacyFallbackTest {

    private val owner = 7L

    /** The resume of an unstamped parked call, with the chat's binding looked up by [bound]. */
    private fun unstampedResumeNotPresent(bound: suspend () -> Long?): Boolean = runBlocking {
        parkedTurnNotPresent(presence = null) { boundToOthersTelegramChat(boundChatId = bound, ownerChatId = { owner }) }
    }

    @Test
    fun boundToSomeoneElsesChatResumesNotPresent() {
        assertTrue(unstampedResumeNotPresent { 42L })
    }

    @Test
    fun boundToHisOwnChatResumesPresent() {
        assertFalse(unstampedResumeNotPresent { owner })
    }

    @Test
    fun noBindingResumesPresent() {
        assertFalse(unstampedResumeNotPresent { null })
    }

    @Test
    fun failedLookupResumesNotPresent() {
        assertTrue("fail closed", unstampedResumeNotPresent { throw IllegalStateException("database closed") })
    }

    @Test
    fun noOwnerSetCountsAsSomeoneElse() {
        val notPresent = runBlocking { boundToOthersTelegramChat(boundChatId = { 42L }, ownerChatId = { null }) }
        assertTrue(notPresent)
    }

    @Test
    fun aStampAlwaysWins() {
        runBlocking {
            assertFalse(parkedTurnNotPresent(presence = true) { true })
            assertTrue(parkedTurnNotPresent(presence = false) { false })
        }
    }
}

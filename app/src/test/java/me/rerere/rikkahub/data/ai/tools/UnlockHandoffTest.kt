package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.local.UnlockHandoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** P9g - a locked phone asks the owner to unlock, and the task goes on when they do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnlockHandoffTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
    private val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))

    @Test
    fun `an unlocked phone goes on at once, with no notice`() = runBlocking {
        keyguard.setKeyguardLocked(false)
        assertTrue(UnlockHandoff.awaitUnlock(app, waitMs = 1_000))
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test
    fun `a locked phone asks, goes on once unlocked, and takes the notice down`() = runBlocking {
        keyguard.setKeyguardLocked(true)
        keyguard.setIsKeyguardSecure(true)
        val waiting = async { UnlockHandoff.awaitUnlock(app, waitMs = 10_000) }
        delay(100)
        assertEquals(1, notifications.allNotifications.size)
        keyguard.setKeyguardLocked(false)
        assertTrue(waiting.await())
        assertEquals(0, notifications.allNotifications.size)
    }

    @Test
    fun `a phone that stays locked gives up after the wait`() = runBlocking {
        keyguard.setKeyguardLocked(true)
        keyguard.setIsKeyguardSecure(true)
        assertFalse(UnlockHandoff.awaitUnlock(app, waitMs = 10))
        assertEquals(0, notifications.allNotifications.size)
    }
}

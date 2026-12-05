package me.rerere.rikkahub.ui.activity

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P9c - a voice launch listens at once, and a spoken stop pauses the agent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistVoiceTest {

    @Test
    fun `a voice command or a no-keyboard assist launch listens at once`() {
        assertTrue(launchedByVoice(Intent(Intent.ACTION_VOICE_COMMAND)))
        assertTrue(launchedByVoice(Intent(Intent.ACTION_ASSIST).putExtra(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, false)))
        assertFalse(launchedByVoice(Intent(Intent.ACTION_ASSIST).putExtra(Intent.EXTRA_ASSIST_INPUT_HINT_KEYBOARD, true)))
        assertFalse(launchedByVoice(Intent(Intent.ACTION_ASSIST)))
        assertFalse(launchedByVoice(null))
    }

    @Test
    fun `only a whole stop or pause utterance pauses, in the owner's languages`() {
        assertTrue(isPauseUtterance("Stop."))
        assertTrue(isPauseUtterance("  pause "))
        assertTrue(isPauseUtterance("Dayan!"))
        assertTrue(isPauseUtterance("стоп"))
        assertFalse(isPauseUtterance("stop the music on Spotify"))
        assertFalse(isPauseUtterance("wait for the bus times"))
    }
}

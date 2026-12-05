package me.rerere.rikkahub.assist

import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1 (SOTA round) - pins the assist panel's default posture: the screen context rides along
 * (that is the feature), spoken replies are opt-in. The panel wires these into every send,
 * so a silent default flip would quietly change what leaves the device.
 */
class AssistSettingsDefaultsTest {

    @Test
    fun `assist settings default to context on and voice off`() {
        val settings = Settings()
        assertTrue("screen text defaults on", settings.assistIncludeScreenText)
        assertTrue("screenshot defaults on", settings.assistIncludeScreenshot)
        assertFalse("spoken replies default off", settings.assistVoiceReply)
    }
}

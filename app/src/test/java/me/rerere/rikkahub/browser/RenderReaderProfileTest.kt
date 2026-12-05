package me.rerere.rikkahub.browser

import androidx.webkit.Profile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pages read in the background (web_extract's render rung, deep research) used to render in the
 * conversation's own browser session, which runs in the default WebView profile - the one with
 * the user's logins. A page read for research could then act as the user on any site they were
 * signed in to. Background reads now get their own session and profile, or no render at all.
 */
class RenderReaderProfileTest {

    @Test
    fun `a background read never uses the conversation's own browser session`() {
        val session = renderSessionFor("conv-1", separateProfileSupported = true)!!
        assertNotEquals("conv-1", session.key)
        // The default profile is where the user's logins live.
        assertNotEquals(Profile.DEFAULT_PROFILE_NAME, session.profileName)
    }

    @Test
    fun `without a separate profile the page is not rendered`() {
        // Never fall back to the logged-in profile; the source stays "not read".
        assertNull(renderSessionFor("conv-1", separateProfileSupported = false))
    }

    @Test
    fun `the background profile refuses third-party cookies`() {
        assertFalse(acceptsThirdPartyCookies(RenderReader.BACKGROUND_PROFILE))
        // Agent browsing in the user's own profile keeps them, so signed-in sites still work.
        assertTrue(acceptsThirdPartyCookies(null))
    }
}

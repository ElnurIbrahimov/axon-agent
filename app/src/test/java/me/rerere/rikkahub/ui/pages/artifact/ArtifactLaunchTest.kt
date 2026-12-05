package me.rerere.rikkahub.ui.pages.artifact

import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** U5 - only Axon's own shortcut can make the main activity open a page, and only once. */
class ArtifactLaunchTest {

    @Test
    fun `a token opens its page once, and an unknown one opens nothing`() {
        val page = Screen.WebView(contentId = "c1", storageHost = "h1", artifactId = "a1")
        val token = ArtifactLaunch.offer(page)
        assertEquals(page, ArtifactLaunch.claim(token))
        assertNull("used", ArtifactLaunch.claim(token))
        assertNull("forged", ArtifactLaunch.claim("not-a-token"))
        assertNull(ArtifactLaunch.claim(null))
    }

    @Test
    fun `each artifact has its own shortcut`() {
        assertEquals("artifact-a1", ArtifactShortcuts.shortcutId("a1"))
    }
}

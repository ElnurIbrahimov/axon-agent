package me.rerere.rikkahub.ui.pages.chat

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteArgsOnceTest {

    @Test
    fun `shared text is put in the input once, not again on returning to the chat`() {
        val handle = SavedStateHandle()
        val args = RouteArgsOnce(handle)

        assertTrue(args.claim())
        assertFalse(args.claim())
        // After the app is restored from the background, the saved flag still holds.
        assertFalse(RouteArgsOnce(handle).claim())
    }
}

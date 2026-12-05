package me.rerere.rikkahub.ui.context

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R9.8: Quote, Explain and Read-from-here take the selection through the clipboard. When the
 * copy did not land, they read what was copied before (a password, say) and Explain sent it to
 * the model. Nothing is taken then.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CopySelectionTextTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    @Test
    fun `a copy that never lands takes nothing, not the old clipboard`() = runBlocking<Unit> {
        clipboard.setPrimaryClip(ClipData.newPlainText("copied before", "my secret password"))
        assertNull(copySelectionText(context) { /* the selection's Copy did nothing */ })
    }

    @Test
    fun `a copy that lands is taken`() = runBlocking<Unit> {
        clipboard.setPrimaryClip(ClipData.newPlainText("copied before", "my secret password"))
        val taken = copySelectionText(context) { clipboard.setPrimaryClip(ClipData.newPlainText("selection", "the selected words")) }
        assertEquals("the selected words", taken)
    }
}

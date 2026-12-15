package me.rerere.rikkahub.ui.context

import android.app.Application
import android.content.ClipData
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Quote, Explain and Read from here take the selection through the selection menu's own Copy.
 * That Copy used to land on the system clipboard, over whatever he had copied, and when it did
 * not land in time the action silently did nothing. The copy is now taken before it reaches the
 * system clipboard; a miss comes back as null, which the menu reports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SelectionCaptureTest {

    @get:Rule
    val compose = createComposeRule()

    // Below API 28: the long press starts the platform magnifier there, which Robolectric cannot
    // draw (its popup has no Surface and crashes on dismiss).
    @Config(sdk = [26])
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun `a real selection's Copy lands in the capture, and the system clipboard keeps his text`() {
        val system = SystemClipboard().apply { current = entry("my secret password") }
        val capture = SelectionCapture(system)
        compose.setContent {
            // As the chat provides it around a reply (QuotableSelection).
            CompositionLocalProvider(LocalClipboard provides capture) {
                SelectionContainer { Text("Quote this sentence", Modifier.testTag("reply")) }
            }
        }
        compose.onNodeWithTag("reply").performTouchInput { longClick(center) }
        compose.waitForIdle()

        // The action waits for the selection's Copy, which is then pressed (Ctrl+C).
        val taken = GlobalScope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            capture.capture(timeoutMs = 5_000) {}
        }
        // Key input goes to whatever holds focus: the selection, since the long press. Only the
        // key going down: the selection copies on the release too, and the menu's Copy copies once.
        compose.onNodeWithTag("reply").performKeyInput {
            keyDown(Key.CtrlLeft)
            keyDown(Key.C)
        }
        compose.waitForIdle()

        val text = runBlocking { taken.await() }
        assertTrue("took $text", !text.isNullOrBlank() && text in "Quote this sentence")
        assertEquals(emptyList<String?>(), system.writes)
    }

    /** The system clipboard, as far as the capture can see it. */
    private class SystemClipboard : Clipboard {
        val writes = mutableListOf<String?>()
        var current: ClipEntry? = null

        override suspend fun getClipEntry(): ClipEntry? = current

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes += clipEntry?.clipData?.getItemAt(0)?.text?.toString()
            current = clipEntry
        }
    }

    private fun entry(text: String) = ClipEntry(ClipData.newPlainText("plain text", text))

    @Test
    fun `the selection is taken without touching the system clipboard`() = runBlocking {
        val system = SystemClipboard().apply { current = entry("my secret password") }
        val capture = SelectionCapture(system)

        // The selection's Copy writes a dispatch later, as SelectionContainer does.
        val taken = capture.capture { launch { capture.setClipEntry(entry("the selected words")) } }

        assertEquals("the selected words", taken)
        assertEquals(emptyList<String?>(), system.writes)
        assertEquals("my secret password", system.getClipEntry()?.clipData?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `his own copy still reaches the system clipboard`() = runBlocking {
        val system = SystemClipboard()
        val capture = SelectionCapture(system)

        capture.setClipEntry(entry("copied on purpose"))

        assertEquals(listOf<String?>("copied on purpose"), system.writes)
    }

    @Test
    fun `a copy that never lands takes nothing, and the next copy is his again`() = runBlocking {
        val system = SystemClipboard().apply { current = entry("my secret password") }
        val capture = SelectionCapture(system)

        assertNull(capture.capture(timeoutMs = 50) { /* the selection's Copy did nothing */ })

        capture.setClipEntry(entry("later copy"))
        assertEquals(listOf<String?>("later copy"), system.writes)
    }
}

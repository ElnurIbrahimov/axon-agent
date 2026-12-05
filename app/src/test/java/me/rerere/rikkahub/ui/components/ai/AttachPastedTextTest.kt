package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

// Robolectric for android.util.Log in the code under test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AttachPastedTextTest {

    @Test
    fun `when the file cannot be written the pasted text goes into the input instead of being lost`() = runBlocking {
        val attached = mutableListOf<UIMessagePart.Document>()
        val typed = mutableListOf<String>()

        val asFile = attachPastedText("a very long paste", { throw IOException("disk full") }, { attached += it }, { typed += it })

        assertFalse(asFile)
        assertTrue(attached.isEmpty())
        assertEquals(listOf("a very long paste"), typed)
    }

    @Test
    fun `a long paste is attached as a file`() = runBlocking {
        val attached = mutableListOf<UIMessagePart.Document>()
        val doc = UIMessagePart.Document(url = "file:///upload/paste.txt", fileName = "paste.txt", mime = "text/plain")

        assertTrue(attachPastedText("a very long paste", { doc }, { attached += it }, { error("not expected") }))
        assertEquals(listOf(doc), attached)
    }
}

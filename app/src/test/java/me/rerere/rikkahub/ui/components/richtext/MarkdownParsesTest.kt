package me.rerere.rikkahub.ui.components.richtext

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric for android.util.Log in the code under test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MarkdownParsesTest {

    @Test
    fun `one text that fails to parse does not stop the message from updating`() = runBlocking {
        val shown = flowOf("a", "boom", "c")
            .parsedEach("test") { if (it == "boom") error("parser bug") else it to it.uppercase() }
            .toList()

        assertEquals(listOf("a" to "A", "c" to "C"), shown)
    }
}

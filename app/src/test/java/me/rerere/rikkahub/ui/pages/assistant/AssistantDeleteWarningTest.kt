package me.rerere.rikkahub.ui.pages.assistant

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import me.rerere.rikkahub.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Deleting an assistant also deletes its chats and memories; the confirm dialog must say so. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantDeleteWarningTest {

    private fun text() = ApplicationProvider.getApplicationContext<Application>().getString(R.string.assistant_page_delete_dialog_text)

    @Test
    fun `the English warning names the chats and memories`() {
        val t = text()
        assertTrue(t, t.contains("chats") && t.contains("memories"))
    }

    @Test
    @Config(qualifiers = "zh")
    fun `the Chinese warning names the chats and memories`() {
        val t = text()
        assertTrue(t, t.contains("对话") && t.contains("记忆"))
    }

    @Test
    @Config(qualifiers = "zh-rTW")
    fun `the Traditional Chinese warning names the chats and memories`() {
        val t = text()
        assertTrue(t, t.contains("對話") && t.contains("記憶"))
    }
}

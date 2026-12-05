package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.robolectric.RuntimeEnvironment
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.ui.theme.ChatFonts
import me.rerere.rikkahub.ui.theme.Inter
import me.rerere.rikkahub.ui.theme.SourceSerifText
import me.rerere.rikkahub.ui.theme.messageTextStyle
import me.rerere.rikkahub.ui.theme.resolveChatFonts
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Replies read in the serif; the user's own messages stay in the sans unless the setting says otherwise. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatReplyFontTest {

    private fun fonts(family: ChatFontFamily, customPath: String = ""): ChatFonts =
        DisplaySetting(chatFontFamily = family, chatCustomFontPath = customPath)
            .resolveChatFonts(RuntimeEnvironment.getApplication())

    @Test
    fun `by default a reply is set in the serif and the user's message in the sans`() {
        assertEquals(ChatFonts(reply = SourceSerifText, user = Inter), fonts(ChatFontFamily.DEFAULT))
    }

    @Test
    fun `the serif setting sets both sides in the bundled serif`() {
        assertEquals(ChatFonts(reply = SourceSerifText, user = SourceSerifText), fonts(ChatFontFamily.SERIF))
    }

    @Test
    fun `monospace applies to both sides, and a missing custom font falls back to the default pair`() {
        assertEquals(ChatFonts(reply = FontFamily.Monospace, user = FontFamily.Monospace), fonts(ChatFontFamily.MONOSPACE))
        assertEquals(ChatFonts(reply = SourceSerifText, user = Inter), fonts(ChatFontFamily.CUSTOM, customPath = "fonts/gone.ttf"))
    }

    @Test
    fun `a reply reads at 18 on 26 in normal weight, a user message keeps the base size`() {
        val base = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium)
        val chatFonts = fonts(ChatFontFamily.DEFAULT)

        val reply = chatFonts.messageTextStyle(base, isUser = false, fontSizeRatio = 1f)
        assertEquals(SourceSerifText, reply.fontFamily)
        assertEquals(18.sp, reply.fontSize)
        assertEquals(26.sp, reply.lineHeight)
        assertEquals(FontWeight.Normal, reply.fontWeight)
        assertEquals(0.sp, reply.letterSpacing)

        val user = chatFonts.messageTextStyle(base, isUser = true, fontSizeRatio = 1.5f)
        assertEquals(Inter, user.fontFamily)
        assertEquals(24.sp, user.fontSize)
        assertEquals((-0.1).sp, user.letterSpacing)
    }
}

package me.rerere.rikkahub.ui.theme

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.DisplaySetting
import java.io.File

/** The two faces a chat is set in: the assistant's replies and the user's own messages. */
data class ChatFonts(val reply: FontFamily, val user: FontFamily)

/** By default replies read in the serif and the user's messages stay in the sans. */
val DefaultChatFonts = ChatFonts(reply = SourceSerifText, user = Inter)

val LocalChatFonts = staticCompositionLocalOf<ChatFonts?> { null }

@Composable
fun ChatFontProvider(
    displaySetting: DisplaySetting,
    content: @Composable () -> Unit,
) {
    val chatFonts = rememberChatFonts(displaySetting)
    CompositionLocalProvider(LocalChatFonts provides chatFonts) {
        content()
    }
}

@Composable
fun rememberChatFonts(displaySetting: DisplaySetting): ChatFonts {
    val context = LocalContext.current
    return remember(
        displaySetting.chatFontFamily,
        displaySetting.chatCustomFontPath,
    ) {
        displaySetting.resolveChatFonts(context)
    }
}

/** The reply face, for previews of how a reply will read. */
@Composable
fun rememberChatFontFamily(displaySetting: DisplaySetting): FontFamily = rememberChatFonts(displaySetting).reply

fun DisplaySetting.resolveChatFonts(context: Context): ChatFonts = when (chatFontFamily) {
    ChatFontFamily.DEFAULT -> DefaultChatFonts
    ChatFontFamily.SERIF -> ChatFonts(reply = SourceSerifText, user = SourceSerifText)
    ChatFontFamily.MONOSPACE -> ChatFonts(reply = FontFamily.Monospace, user = FontFamily.Monospace)
    ChatFontFamily.CUSTOM -> loadCustomFontFamily(context, chatCustomFontPath)
        ?.let { ChatFonts(reply = it, user = it) }
        ?: DefaultChatFonts
}

/**
 * A message's text style. Replies read like a page: the reply face at 18 on 26, normal weight
 * (16.5 read small beside the Claude app's replies; the line pitch stays).
 * The user's messages keep the base size in their own face. Inter keeps its slightly tight
 * tracking; the serif is drawn for reading and wants none.
 */
fun ChatFonts.messageTextStyle(base: TextStyle, isUser: Boolean, fontSizeRatio: Float): TextStyle {
    val family = if (isUser) user else reply
    return base.copy(
        fontSize = if (isUser) base.fontSize * fontSizeRatio else 18.sp * fontSizeRatio,
        // A bubble reads tighter than a page: 24 for the user's text, 26 for replies.
        lineHeight = (if (isUser) 24.sp else 26.sp) * fontSizeRatio,
        fontFamily = family,
        fontWeight = if (isUser) base.fontWeight else FontWeight.Normal,
        letterSpacing = if (family == Inter) (-0.1).sp else 0.sp,
        // Balanced lines: no lone short word at the end of a paragraph.
        lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph,
    )
}

private fun loadCustomFontFamily(context: Context, relativePath: String): FontFamily? {
    val file = resolveFilesDirFile(context, relativePath) ?: return null
    if (!file.isFile) return null
    return runCatching {
        Typeface.createFromFile(file)
        FontFamily(Font(file))
    }.getOrNull()
}

private fun resolveFilesDirFile(context: Context, relativePath: String): File? {
    if (relativePath.isBlank()) return null
    val filesDir = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return null
    val file = runCatching { File(filesDir, relativePath).canonicalFile }.getOrNull() ?: return null
    return file.takeIf { it.path.startsWith("${filesDir.path}${File.separator}") }
}

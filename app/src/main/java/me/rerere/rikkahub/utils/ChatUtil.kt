package me.rerere.rikkahub.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.Navigator
import kotlin.uuid.Uuid

private const val TAG = "ChatUtil"

/** A chat route carries its starting text as Base64, so any character survives the trip. */
internal fun encodeRouteText(text: String?): String? = text?.takeIf { it.isNotEmpty() }?.base64Encode()

/** The route's starting text; text that is not Base64 (a caller that passed it raw) opens as written. */
internal fun decodeRouteText(text: String?): String? = text?.let { raw ->
    try {
        raw.base64Decode()
    } catch (_: IllegalArgumentException) {
        raw
    }
}

fun navigateToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
) {
    Log.i(TAG, "navigateToChatPage: navigate to $chatId")
    // Push, do not wipe. `clearAndNavigate` dropped the whole back stack,
    // so opening a chat from Search/History/Favorites made Back leave the app instead of returning
    // to the list the user came from.
    navigator.navigate(
        Screen.Chat(
            id = chatId.toString(),
            text = encodeRouteText(initText),
            files = initFiles.map { it.toString() },
            nodeId = nodeId?.toString(),
        )
    )
}

/**
 * Opens a chat in the open chat's place: a drawer pick, New chat, a room switch. Asides, forks,
 * "Ask directly" and the list pages keep [navigateToChatPage], so Back still returns to them.
 */
fun switchToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
) {
    Log.i(TAG, "switchToChatPage: switch to $chatId")
    navigator.switchChat(Screen.Chat(id = chatId.toString(), text = encodeRouteText(initText)))
}

/**
 * Opens the chat chosen on the share screen in that screen's place, so Back from the chat goes
 * where he was before sharing, never to "Select an assistant" again.
 */
fun openSharedInChat(
    navigator: Navigator,
    initText: String?,
    initFiles: List<Uri>,
    chatId: Uuid = Uuid.random(),
) {
    navigator.leaveTo(Screen.Chat(id = chatId.toString(), text = encodeRouteText(initText), files = initFiles.map { it.toString() }))
}

fun Context.copyMessageToClipboard(message: UIMessage) {
    // Citation chips become numbered references with the sources listed, never raw ids.
    this.writeClipboardText(me.rerere.rikkahub.ui.components.message.cleanShareText(message.toText(), message.parts))
}

/** The reply as plain text: no Markdown marks. */
fun Context.copyMessageAsPlainText(message: UIMessage) {
    this.writeClipboardText(
        me.rerere.rikkahub.ui.components.message.cleanShareText(message.toText(), message.parts).stripMarkdown(),
    )
}

/** The reply as formatted text: pasted into Docs, Word or mail it keeps bold, code and lists. */
fun Context.copyMessageFormatted(message: UIMessage) {
    val markdown = me.rerere.rikkahub.ui.components.message.cleanShareText(message.toText(), message.parts)
    val clipboard = getSystemService(android.content.ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(android.content.ClipData.newHtmlText("message", markdown.stripMarkdown(), markdownToHtml(markdown)))
}

/** Markdown as HTML (GitHub flavour), for formatted copies. */
internal fun markdownToHtml(markdown: String): String {
    val flavour = org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor()
    val tree = org.intellij.markdown.parser.MarkdownParser(flavour).buildMarkdownTreeFromString(markdown)
    return org.intellij.markdown.html.HtmlGenerator(markdown, tree, flavour).generateHtml()
}

private val ALLOWED_MIME_TYPES = setOf(
    "text/plain", "text/html", "text/css", "text/javascript", "text/csv", "text/xml",
    "application/json", "application/javascript", "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/epub+zip"
)

private val ALLOWED_FILE_EXTENSIONS = setOf(
    "txt", "md", "csv", "json", "js", "jsx", "mjs", "cjs",
    "html", "css", "vue", "svelte", "xml", "agc",
    "py", "rb", "lua", "luau", "sql", "java", "kt", "ts", "tsx",
    "dart", "php", "swift", "go",
    "bat", "cmd", "ps1", "psm1", "sh", "bash", "zsh", "fish",
    "c", "h", "cpp", "cc", "cxx", "hpp", "hh", "hxx",
    "rs", "cs", "markdown", "mdx",
    "toml", "ini", "env", "gradle", "kts", "properties",
    "proto", "graphql", "gql", "yml", "yaml"
)

fun isAllowedFileType(fileName: String, mime: String): Boolean {
    if (mime in ALLOWED_MIME_TYPES || mime.startsWith("text/")) return true
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return extension in ALLOWED_FILE_EXTENSIONS
}

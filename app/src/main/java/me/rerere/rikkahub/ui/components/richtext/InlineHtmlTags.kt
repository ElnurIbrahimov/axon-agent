package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode

/** An inline HTML tag a reply may use (<sup>, <kbd>...), drawn by the Markdown renderer itself. */
internal data class InlineHtmlTag(val name: String, val closing: Boolean)

private val INLINE_TAG_REGEX = Regex("(?i)^<(/?)(sup|sub|u|ins|mark|kbd|small|b|strong|i|em|s|del|strike|code)\\s*>$")

/** The inline tag [text] is (a bare tag, no attributes), or null. */
internal fun inlineHtmlTag(text: String): InlineHtmlTag? =
    INLINE_TAG_REGEX.matchEntire(text.trim())?.let { InlineHtmlTag(it.groupValues[2].lowercase(), it.groupValues[1] == "/") }

internal fun inlineTagStyle(name: String, colorScheme: ColorScheme): SpanStyle = when (name) {
    "sup" -> SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)
    "sub" -> SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em)
    "u", "ins" -> SpanStyle(textDecoration = TextDecoration.Underline)
    "mark" -> SpanStyle(background = colorScheme.tertiaryContainer, color = colorScheme.onTertiaryContainer)
    "kbd", "code" -> SpanStyle(fontFamily = JetbrainsMono, fontSize = 0.88.em, background = colorScheme.surfaceContainerHighest)
    "small" -> SpanStyle(fontSize = 0.85.em)
    "b", "strong" -> SpanStyle(fontWeight = FontWeight.SemiBold)
    "i", "em" -> SpanStyle(fontStyle = FontStyle.Italic)
    else -> SpanStyle(textDecoration = TextDecoration.LineThrough)
}

private fun ASTNode.inlineTagIn(content: String): InlineHtmlTag? =
    if (type == MarkdownTokenTypes.HTML_TAG) inlineHtmlTag(content.substring(startOffset, endOffset)) else null

/**
 * Appends a run of inline nodes, drawing the text between a matching pair of inline HTML tags
 * (x<sup>2</sup>, <kbd>Ctrl</kbd>) in that tag's style. Such a reply used to switch to the HTML
 * renderer, which has no find-in-chat or read-along. A tag with no partner (still streaming, or
 * stray) is left out rather than shown as markup.
 */
internal fun AnnotatedString.Builder.appendInlineChildren(
    children: List<ASTNode>,
    content: String,
    colorScheme: ColorScheme,
    appendOne: AnnotatedString.Builder.(ASTNode) -> Unit,
) {
    var i = 0
    while (i < children.size) {
        val node = children[i]
        val tag = node.inlineTagIn(content)
        if (tag == null) {
            appendOne(node)
            i++
            continue
        }
        if (!tag.closing) {
            val close = matchingClose(children, i, tag.name, content)
            if (close > i) {
                withStyle(inlineTagStyle(tag.name, colorScheme)) {
                    appendInlineChildren(children.subList(i + 1, close), content, colorScheme, appendOne)
                }
                i = close + 1
                continue
            }
        }
        i++
    }
}

private fun matchingClose(children: List<ASTNode>, open: Int, name: String, content: String): Int {
    var depth = 0
    for (j in open + 1 until children.size) {
        val tag = children[j].inlineTagIn(content) ?: continue
        if (tag.name != name) continue
        if (!tag.closing) {
            depth++
        } else if (depth == 0) {
            return j
        } else {
            depth--
        }
    }
    return -1
}

package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import kotlin.math.roundToInt

/**
 * An inline HTML tag a reply may use (<sup>, <kbd>, a styled <span>, a link...), drawn by the
 * Markdown renderer itself. [attrs] is the attribute text of a <span>, <font> or <a>.
 */
internal data class InlineHtmlTag(val name: String, val closing: Boolean, val attrs: String = "")

private val INLINE_TAG_REGEX = Regex("(?i)^<(/?)(sup|sub|u|ins|mark|kbd|small|b|strong|i|em|s|del|strike|code)\\s*>$")

/** Inline tags that carry what they do in their attributes: a look (<span>, <font>) or a link (<a>). */
private val ATTRIBUTE_TAGS = setOf("span", "font", "a")

/**
 * The inline tag [text] is, or null: a bare tag of the list above, or a <span> or <font>, which
 * carry their look in their attributes (style, color, size, face), or an <a href>.
 */
internal fun inlineHtmlTag(text: String): InlineHtmlTag? {
    val tag = text.trim()
    INLINE_TAG_REGEX.matchEntire(tag)?.let { return InlineHtmlTag(it.groupValues[2].lowercase(), it.groupValues[1] == "/") }
    val styled = htmlTagParts(tag)?.takeIf { it.name in ATTRIBUTE_TAGS } ?: return null
    return InlineHtmlTag(styled.name, styled.closing, styled.attrs)
}

/**
 * What drawing the inline HTML of one paragraph needs: the link colour, whether a lone <span>,
 * <font> or <a> shows as written (in finished text it is a mention; in text still being written its
 * partner may be coming), and the size the text has reached through nested tags so far.
 */
internal class InlineHtmlContext(val linkColor: Color, val lonesAreText: Boolean) {
    /** The size of the text being appended, as a multiple of its paragraph's. */
    var fontScale = 1f
}

internal fun inlineTagStyle(tag: InlineHtmlTag, colorScheme: ColorScheme): SpanStyle = when (tag.name) {
    "sup" -> SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)
    "sub" -> SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em)
    "u", "ins" -> SpanStyle(textDecoration = TextDecoration.Underline)
    "mark" -> SpanStyle(background = colorScheme.tertiaryContainer, color = colorScheme.onTertiaryContainer)
    "kbd", "code" -> SpanStyle(fontFamily = JetbrainsMono, fontSize = 0.88.em, background = colorScheme.surfaceContainerHighest)
    "small" -> SpanStyle(fontSize = 0.85.em)
    "b", "strong" -> SpanStyle(fontWeight = FontWeight.SemiBold)
    "i", "em" -> SpanStyle(fontStyle = FontStyle.Italic)
    "span", "font" -> htmlTagSpanStyle(tag.name, htmlAttributes(tag.attrs)) ?: SpanStyle()
    "a" -> SpanStyle()
    else -> SpanStyle(textDecoration = TextDecoration.LineThrough)
}

private fun ASTNode.inlineTagIn(content: String): InlineHtmlTag? =
    if (type == MarkdownTokenTypes.HTML_TAG) inlineHtmlTag(content.substring(startOffset, endOffset)) else null

/**
 * Appends a run of inline nodes, drawing the text between a matching pair of inline HTML tags
 * (x<sup>2</sup>, <kbd>Ctrl</kbd>, <span style="color:red">) in that tag's style, and between
 * <a href> and </a> as a link (opened by the same safe handler as a Markdown link). Such a reply used
 * to switch to the HTML renderer, which has no find-in-chat or read-along. A bare tag with no partner
 * (still streaming, or stray) is left out rather than shown as markup; a lone <span>, <font> or <a>
 * in finished text ("wrap it in a <span>") shows as written ([InlineHtmlContext.lonesAreText]).
 * Sizes are clamped as they nest, so <span 3em> inside <span 3em> cannot blow a line up.
 */
internal fun AnnotatedString.Builder.appendInlineChildren(
    children: List<ASTNode>,
    content: String,
    colorScheme: ColorScheme,
    html: InlineHtmlContext?,
    appendOne: AnnotatedString.Builder.(ASTNode) -> Unit,
) {
    val tags = arrayOfNulls<InlineHtmlTag>(children.size)
    for (i in children.indices) tags[i] = children[i].inlineTagIn(content)
    appendInlineRange(children, 0, children.size, tags, matchingCloses(tags), content, colorScheme, html, appendOne)
}

/**
 * Children [from] until [to] of [children]; [closes] holds each start tag's partner, found for the
 * whole list at once. Each tag with no partner used to look for one to the end of the paragraph, so
 * k of them cost k scans of it.
 */
private fun AnnotatedString.Builder.appendInlineRange(
    children: List<ASTNode>,
    from: Int,
    to: Int,
    tags: Array<InlineHtmlTag?>,
    closes: IntArray,
    content: String,
    colorScheme: ColorScheme,
    html: InlineHtmlContext?,
    appendOne: AnnotatedString.Builder.(ASTNode) -> Unit,
) {
    var i = from
    while (i < to) {
        val node = children[i]
        val tag = tags[i]
        if (tag == null) {
            appendOne(node)
            i++
            continue
        }
        if (!tag.closing) {
            // A partner past this range (the tags cross: <b><i></b></i>) is none here.
            val close = closes[i].takeIf { it in (i + 1) until to } ?: -1
            if (close > i) {
                val href = if (tag.name == "a") htmlAttributes(tag.attrs)["href"]?.trim().orEmpty() else ""
                if (href.isNotEmpty()) {
                    withLink(LinkAnnotation.Url(href)) {
                        withStyle(SpanStyle(color = html?.linkColor ?: colorScheme.primary, textDecoration = TextDecoration.Underline)) {
                            appendInlineRange(children, i + 1, close, tags, closes, content, colorScheme, html, appendOne)
                        }
                    }
                } else {
                    val scale = html?.fontScale ?: 1f
                    val style = inlineTagStyle(tag, colorScheme).clampedSize(scale)
                    html?.fontScale = scaleAfter(style, scale)
                    withStyle(style) {
                        appendInlineRange(children, i + 1, close, tags, closes, content, colorScheme, html, appendOne)
                    }
                    html?.fontScale = scale
                }
                i = close + 1
                continue
            }
        }
        // No partner: a lone <span>, <font> or <a> in finished prose is a mention, shown as written.
        if (tag.name in ATTRIBUTE_TAGS && html?.lonesAreText == true) append(content.substring(node.startOffset, node.endOffset))
        i++
    }
}

/** [this] with an em size that keeps the text, at [scale] of its paragraph so far, within MIN_EM..MAX_EM of it. */
private fun SpanStyle.clampedSize(scale: Float): SpanStyle {
    if (!fontSize.isEm) return this
    val reached = (scale * fontSize.value).coerceIn(MIN_EM, MAX_EM)
    return copy(fontSize = (reached / scale).em)
}

/** The text's size, as a multiple of its paragraph's, inside [style] (sp sizes read against a 16sp body). */
private fun scaleAfter(style: SpanStyle, scale: Float): Float = when {
    style.fontSize.isEm -> scale * style.fontSize.value
    style.fontSize.isSp -> (style.fontSize.value / BODY_SP).coerceIn(MIN_EM, MAX_EM)
    else -> scale
}

private const val BODY_SP = 16f

/**
 * For each start tag in [tags], the index of the end tag that closes it (tags of one name nest), or
 * -1; one pass over the list.
 */
internal fun matchingCloses(tags: Array<InlineHtmlTag?>): IntArray {
    val closes = IntArray(tags.size) { -1 }
    val waiting = HashMap<String, ArrayList<Int>>()
    for (j in tags.indices) {
        val tag = tags[j] ?: continue
        val opens = waiting.getOrPut(tag.name) { ArrayList() }
        if (!tag.closing) {
            opens += j
        } else if (opens.isNotEmpty()) {
            closes[opens.removeAt(opens.lastIndex)] = j
        }
    }
    return closes
}

/**
 * The look a <span style="..."> or a <font color size face> asks for, or null when it asks for
 * nothing drawn here. A <font>'s own attributes win over its style.
 */
internal fun htmlTagSpanStyle(name: String, attrs: Map<String, String>): SpanStyle? {
    var style = attrs["style"]?.let(::cssSpanStyle)
    fun add(more: SpanStyle) {
        style = style?.merge(more) ?: more
    }
    if (name == "font") {
        attrs["face"]?.let(::cssFontFamily)?.let { add(SpanStyle(fontFamily = it)) }
        attrs["color"]?.let(::cssColor)?.takeIf { it.alpha >= MIN_TEXT_ALPHA }?.let { add(SpanStyle(color = it)) }
        attrs["size"]?.let(::fontTagSize)?.let { add(SpanStyle(fontSize = it)) }
    }
    return style
}

/** The declarations of a CSS style attribute, by lower-case property. */
internal fun cssDeclarations(css: String): Map<String, String> = css.split(';').mapNotNull { declaration ->
    val colon = declaration.indexOf(':')
    if (colon <= 0) {
        null
    } else {
        declaration.substring(0, colon).trim().lowercase() to
            declaration.substring(colon + 1).trim().removeSuffix("!important").trim()
    }
}.toMap()

/** What of a CSS style attribute text can show: colours, weight, slant, size, family and lines. */
internal fun cssSpanStyle(css: String): SpanStyle? {
    var style: SpanStyle? = null
    fun add(more: SpanStyle) {
        style = style?.merge(more) ?: more
    }
    for ((property, value) in cssDeclarations(css)) {
        when (property) {
            // Text so faint it can hardly be read is drawn in the paragraph's own colour.
            "color" -> cssColor(value)?.takeIf { it.alpha >= MIN_TEXT_ALPHA }?.let { add(SpanStyle(color = it)) }
            "background-color", "background" -> cssColor(value)?.let { add(SpanStyle(background = it)) }
            "font-weight" -> cssFontWeight(value)?.let { add(SpanStyle(fontWeight = it)) }
            "font-style" -> when (value.lowercase()) {
                "italic", "oblique" -> add(SpanStyle(fontStyle = FontStyle.Italic))
                "normal" -> add(SpanStyle(fontStyle = FontStyle.Normal))
            }
            "font-size" -> cssFontSize(value)?.let { add(SpanStyle(fontSize = it)) }
            "font-family" -> cssFontFamily(value)?.let { add(SpanStyle(fontFamily = it)) }
            "text-decoration", "text-decoration-line" -> cssTextDecoration(value)?.let { add(SpanStyle(textDecoration = it)) }
        }
    }
    return style
}

/** A CSS colour: #rgb, #rgba, #rrggbb, #rrggbbaa, rgb()/rgba(), or a common name. */
internal fun cssColor(value: String): Color? {
    val v = value.trim().lowercase()
    if (v.startsWith("#")) {
        val hex = v.substring(1)
        if (hex.isEmpty() || hex.any { Character.digit(it, 16) < 0 }) return null
        return when (hex.length) {
            3, 4 -> hex.map { Character.digit(it, 16) * 17 }.let { Color(it[0], it[1], it[2], it.getOrElse(3) { 255 }) }
            6, 8 -> hex.chunked(2).map { it.toInt(16) }.let { Color(it[0], it[1], it[2], it.getOrElse(3) { 255 }) }
            else -> null
        }
    }
    if (v.startsWith("rgb")) {
        val inside = v.substringAfter('(', "").substringBefore(')', "")
        val parts = inside.split(',', ' ', '/').filter { it.isNotBlank() }
        if (parts.size != 3 && parts.size != 4) return null
        val red = rgbChannel(parts[0]) ?: return null
        val green = rgbChannel(parts[1]) ?: return null
        val blue = rgbChannel(parts[2]) ?: return null
        val alpha = if (parts.size == 4) rgbAlpha(parts[3]) ?: return null else 255
        return Color(red, green, blue, alpha)
    }
    return NAMED_COLORS[v]
}

private fun rgbChannel(text: String): Int? = if (text.endsWith("%")) {
    text.removeSuffix("%").toFloatOrNull()?.takeIf { it in 0f..100f }?.let { (it * 2.55f).roundToInt() }
} else {
    text.toFloatOrNull()?.takeIf { it in 0f..255f }?.roundToInt()
}

private fun rgbAlpha(text: String): Int? = if (text.endsWith("%")) {
    text.removeSuffix("%").toFloatOrNull()?.takeIf { it in 0f..100f }?.let { (it * 2.55f).roundToInt() }
} else {
    text.toFloatOrNull()?.takeIf { it in 0f..1f }?.let { (it * 255f).roundToInt() }
}

private val NAMED_COLORS: Map<String, Color> = mapOf(
    "black" to Color(0xFF000000), "white" to Color(0xFFFFFFFF), "red" to Color(0xFFFF0000),
    "green" to Color(0xFF008000), "lime" to Color(0xFF00FF00), "blue" to Color(0xFF0000FF),
    "navy" to Color(0xFF000080), "yellow" to Color(0xFFFFFF00), "orange" to Color(0xFFFFA500),
    "purple" to Color(0xFF800080), "pink" to Color(0xFFFFC0CB), "brown" to Color(0xFFA52A2A),
    "gray" to Color(0xFF808080), "grey" to Color(0xFF808080), "silver" to Color(0xFFC0C0C0),
    "cyan" to Color(0xFF00FFFF), "aqua" to Color(0xFF00FFFF), "magenta" to Color(0xFFFF00FF),
    "fuchsia" to Color(0xFFFF00FF), "teal" to Color(0xFF008080), "maroon" to Color(0xFF800000),
    "olive" to Color(0xFF808000), "gold" to Color(0xFFFFD700), "crimson" to Color(0xFFDC143C),
    "darkred" to Color(0xFF8B0000), "darkgreen" to Color(0xFF006400), "darkblue" to Color(0xFF00008B),
)

private fun cssFontWeight(value: String): FontWeight? = when (val weight = value.trim().lowercase()) {
    "normal" -> FontWeight.Normal
    "bold", "bolder" -> FontWeight.Bold
    "lighter" -> FontWeight.Light
    else -> weight.toIntOrNull()?.takeIf { it in 1..1000 }?.let { FontWeight(it) }
}

/** A text colour less opaque than this would leave words all but invisible: it is ignored. */
private const val MIN_TEXT_ALPHA = 0.35f

/** Sizes stay readable: a written 100px would push the reply off the screen. */
private const val MIN_SP = 8f
private const val MAX_SP = 40f
private const val MIN_EM = 0.5f
private const val MAX_EM = 3f

private val FONT_SIZE_KEYWORDS = mapOf(
    "xx-small" to 0.6f, "x-small" to 0.75f, "small" to 0.89f, "medium" to 1f, "large" to 1.2f,
    "x-large" to 1.5f, "xx-large" to 2f, "smaller" to 0.833f, "larger" to 1.2f,
)

/** A CSS font size: em, rem and % relative to the text around it; px and pt as sp. */
internal fun cssFontSize(value: String): TextUnit? {
    val v = value.trim().lowercase()
    FONT_SIZE_KEYWORDS[v]?.let { return it.em }
    fun number(suffix: String): Float? =
        if (v.endsWith(suffix)) v.removeSuffix(suffix).trim().toFloatOrNull()?.takeIf { it > 0f } else null
    number("rem")?.let { return it.coerceIn(MIN_EM, MAX_EM).em }
    number("em")?.let { return it.coerceIn(MIN_EM, MAX_EM).em }
    number("%")?.let { return (it / 100f).coerceIn(MIN_EM, MAX_EM).em }
    number("pt")?.let { return (it * 4f / 3f).coerceIn(MIN_SP, MAX_SP).sp }
    val length = number("px") ?: number("sp") ?: number("dp") ?: v.toFloatOrNull()?.takeIf { it > 0f }
    return length?.coerceIn(MIN_SP, MAX_SP)?.sp
}

private val FONT_TAG_SCALE = floatArrayOf(0.625f, 0.8125f, 1f, 1.125f, 1.5f, 2f, 3f)

/** A <font size>: 1 to 7 (3 is normal), or +n / -n from 3. */
private fun fontTagSize(value: String): TextUnit? {
    val v = value.trim()
    val level = when {
        v.startsWith("+") || v.startsWith("-") -> v.toIntOrNull()?.let { 3 + it }
        else -> v.toIntOrNull()
    } ?: return null
    return FONT_TAG_SCALE[level.coerceIn(1, 7) - 1].em
}

private fun cssFontFamily(value: String): FontFamily? {
    val family = value.split(',').firstOrNull()?.trim()?.trim('"', '\'')?.lowercase() ?: return null
    return when {
        "mono" in family || "courier" in family || "consol" in family -> FontFamily.Monospace
        "sans" in family || "arial" in family || "helvetica" in family -> FontFamily.SansSerif
        "serif" in family || "georgia" in family || "times" in family -> FontFamily.Serif
        "cursive" in family -> FontFamily.Cursive
        else -> null
    }
}

private fun cssTextDecoration(value: String): TextDecoration? {
    val words = value.lowercase().split(' ', '\t').filter { it.isNotBlank() }
    val lines = buildList {
        if ("underline" in words) add(TextDecoration.Underline)
        if ("line-through" in words) add(TextDecoration.LineThrough)
    }
    return when (lines.size) {
        0 -> if ("none" in words) TextDecoration.None else null
        1 -> lines.first()
        else -> TextDecoration.combine(lines)
    }
}

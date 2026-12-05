package me.rerere.rikkahub.data.documents

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser
import java.net.URI

/** A formula in a Markdown text: its TeX and whether it stands on its own line. */
data class MathSpan(val tex: String, val display: Boolean)

/**
 * Markdown as safe, standalone HTML for an exported file (opened later in any browser): GFM
 * headings, lists, tables, emphasis, code and links render; raw HTML in the text is shown as
 * text, never parsed; pictures become their alt text (an export never loads anything); links are
 * made safe (no javascript:). Formulas go through [math] (KaTeX MathML from the document engine);
 * without it they stay as TeX in a code span.
 */
fun exportMarkdownHtml(markdown: String, math: (MathSpan) -> String? = { null }): String {
    val (text, spans) = extractMath(markdown)
    val tree = MarkdownParser(SafeExportFlavour).buildMarkdownTreeFromString(text)
    var html = HtmlGenerator(text, tree, SafeExportFlavour).generateHtml()
    // The generator wraps everything in <body>; the export puts it in its own container.
    html = html.removePrefix("<body>").removeSuffix("</body>")
    spans.forEachIndexed { i, span ->
        val rendered = math(span)?.takeIf { it.trimStart().startsWith("<math") }
            ?: "<code class=\"math\">${escapeHtmlText(span.tex)}</code>"
        val replacement = if (span.display) "<div class=\"math-display\">$rendered</div>" else rendered
        html = html.replace(placeholder(i), replacement)
    }
    return html
}

/**
 * [markdown] with each formula (`$…$`, `$$…$$`, `\(…\)`, `\[…\]`) outside code replaced by a
 * placeholder word, and the formulas in order. Dollar amounts ("$5 and $10") are not formulas:
 * an inline `$` must hug its text and the closing one must not be followed by a digit.
 */
fun extractMath(markdown: String): Pair<String, List<MathSpan>> {
    val spans = mutableListOf<MathSpan>()
    val out = StringBuilder()
    val lines = markdown.replace("\r\n", "\n").split('\n')
    var fence: String? = null
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()
        if (fence != null) {
            out.append(line).append('\n')
            if (trimmed.startsWith(fence)) fence = null
            i++
            continue
        }
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            fence = trimmed.take(3)
            out.append(line).append('\n')
            i++
            continue
        }
        // A display block: $$ or \[ on its own line, until the closing line.
        val opener = when (trimmed.trimEnd()) {
            "$$" -> "$$"
            "\\[" -> "\\]"
            else -> null
        }
        if (opener != null) {
            val body = StringBuilder()
            var j = i + 1
            while (j < lines.size && lines[j].trim() != opener) {
                body.append(lines[j]).append('\n')
                j++
            }
            if (j < lines.size) {
                spans += MathSpan(body.toString().trim(), display = true)
                out.append('\n').append(placeholder(spans.size - 1)).append("\n\n")
                i = j + 1
                continue
            }
        }
        out.append(inlineMath(line, spans)).append('\n')
        i++
    }
    return out.toString().removeSuffix("\n") to spans
}

private fun inlineMath(line: String, spans: MutableList<MathSpan>): String {
    val out = StringBuilder()
    var k = 0
    while (k < line.length) {
        val ch = line[k]
        if (ch == '`') {
            // An inline code span is copied as it is.
            val run = line.drop(k).takeWhile { it == '`' }.length
            val end = line.indexOf("`".repeat(run), k + run)
            if (end < 0) {
                out.append(line, k, line.length)
                break
            }
            out.append(line, k, end + run)
            k = end + run
            continue
        }
        if (ch == ']' && k + 1 < line.length && line[k + 1] == '(') {
            // A link's destination and title are copied as they are: "$a$" there is part of a URL.
            val end = linkDestinationEnd(line, k + 1)
            if (end > 0) {
                out.append(line, k, end + 1)
                k = end + 1
                continue
            }
        }
        if (ch == '\\' && k + 1 < line.length && (line[k + 1] == '(' || line[k + 1] == '[')) {
            val close = if (line[k + 1] == '(') "\\)" else "\\]"
            val end = line.indexOf(close, k + 2)
            if (end > k + 2) {
                spans += MathSpan(line.substring(k + 2, end).trim(), display = line[k + 1] == '[')
                out.append(placeholder(spans.size - 1))
                k = end + 2
                continue
            }
        }
        if (ch == '\\' && k + 1 < line.length && line[k + 1] == '$') {
            out.append("\\$")
            k += 2
            continue
        }
        if (ch == '$') {
            val display = line.startsWith("$$", k)
            val open = if (display) 2 else 1
            val delimiter = if (display) "$$" else "$"
            val start = k + open
            var end = line.indexOf(delimiter, start)
            while (end > start && line[end - 1] == '\\') end = line.indexOf(delimiter, end + 1)
            val body = if (end > start) line.substring(start, end) else ""
            val after = line.getOrNull(end + open)
            val hugs = body.isNotEmpty() && !body.first().isWhitespace() && !body.last().isWhitespace()
            if (end > start && (display || (hugs && (after == null || !after.isDigit())))) {
                spans += MathSpan(body.trim(), display)
                out.append(placeholder(spans.size - 1))
                k = end + open
                continue
            }
        }
        out.append(ch)
        k++
    }
    return out.toString()
}

/** The index of the ")" that closes the "(" at [open] (nested parentheses and quotes allowed), or -1. */
private fun linkDestinationEnd(line: String, open: Int): Int {
    var depth = 0
    var quote: Char? = null
    var i = open
    while (i < line.length) {
        val c = line[i]
        when {
            c == '\\' -> i++
            quote != null -> if (c == quote) quote = null
            c == '"' || c == '\'' -> quote = c
            c == '(' -> depth++
            c == ')' -> {
                depth--
                if (depth == 0) return i
            }
        }
        i++
    }
    return -1
}

private fun placeholder(i: Int) = "AXONMATHSPAN${i}X"

private fun escapeHtmlText(value: String) = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&#39;")

private val IMAGE_ALT = Regex("^!\\[([^\\]]*)\\]")

/** GFM where raw HTML is text and a picture is its alt text. */
private object SafeExportFlavour : GFMFlavourDescriptor(useSafeLinks = true, absolutizeAnchorLinks = false, makeHttpsAutoLinks = true) {
    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> {
        val escaped = object : GeneratingProvider {
            override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
                visitor.consumeHtml(escapeHtmlText(node.getTextInNode(text).toString()))
            }
        }
        val altText = object : GeneratingProvider {
            override fun processNode(visitor: HtmlGenerator.HtmlGeneratingVisitor, text: String, node: ASTNode) {
                val label = IMAGE_ALT.find(node.getTextInNode(text))?.groupValues?.get(1).orEmpty()
                visitor.consumeHtml("<span class=\"image\">[${escapeHtmlText(label.ifBlank { "image" })}]</span>")
            }
        }
        return super.createHtmlGeneratingProviders(linkMap, baseURI) + mapOf(
            MarkdownElementTypes.HTML_BLOCK to escaped,
            MarkdownTokenTypes.HTML_TAG to escaped,
            MarkdownTokenTypes.HTML_BLOCK_CONTENT to escaped,
            MarkdownElementTypes.IMAGE to altText,
        )
    }
}

/**
 * The print theme of an exported page (the rules of mark.html's @media print block): light,
 * readable on screen and on paper, bordered tables, code boxes, A4 pages.
 */
const val EXPORT_PRINT_CSS: String =
    "@page{size:A4;margin:18mm 16mm}" +
        "body{font-family:Inter,-apple-system,'Segoe UI',Roboto,'Noto Sans',sans-serif;background:#ffffff;color:#1f2328;" +
        "max-width:820px;margin:0 auto;padding:24px;line-height:1.55;font-size:15px}" +
        "h1,h2,h3,h4,h5,h6{line-height:1.25;break-after:avoid;page-break-after:avoid}" +
        "h1,h2{border-bottom:1px solid #d0d7de;padding-bottom:4px}" +
        "table{border-collapse:collapse;width:100%;margin:8px 0}" +
        "th,td{border:1px solid #8c959f;padding:4px 8px;vertical-align:top;text-align:left}" +
        "th{background:#eef1f4}thead{display:table-header-group}" +
        "tr,img,pre,blockquote,.math-display{break-inside:avoid;page-break-inside:avoid}" +
        "pre{background:#f6f8fa;border:1px solid #d0d7de;border-radius:6px;padding:10px;white-space:pre-wrap;word-break:break-word;font-size:13px}" +
        "code{font-family:'JetBrains Mono',Consolas,monospace;background:#f6f8fa;border-radius:3px;padding:0 3px;font-size:.9em}" +
        "pre code{background:transparent;padding:0}" +
        "blockquote{border-left:3px solid #d0d7de;margin:8px 0;padding:0 12px;color:#57606a}" +
        "a{color:#0b57d0}.math-display{text-align:center;margin:10px 0}math{font-size:1.1em}" +
        ".image{color:#8c959f;font-style:italic}"

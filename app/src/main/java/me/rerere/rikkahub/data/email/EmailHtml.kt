package me.rerere.rikkahub.data.email

import java.net.IDN
import java.net.URI
import java.net.URISyntaxException
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/**
 * An HTML mail as plain text. Jsoup only parses: nothing the HTML names is loaded, so a tracking
 * pixel or a remote image is never fetched (images are dropped). A link becomes its label and the
 * domain it goes to, "label (domain)", so the text shows where it leads without its tracking query.
 */
internal object EmailHtml {

    private val DROPPED = "script, style, head, title, img, picture, source, video, audio, iframe, object, embed, svg, form, input, button"
    private val BLOCKS = setOf(
        "p", "div", "tr", "li", "ul", "ol", "table", "blockquote", "section", "article", "header", "footer",
        "h1", "h2", "h3", "h4", "h5", "h6", "pre", "hr",
    )
    private val CELLS = setOf("td", "th")

    fun toText(html: String): String {
        val body = Jsoup.parse(html).body()
        body.select(DROPPED).remove()
        body.select("a[href]").forEach { a ->
            val label = a.text().trim()
            val domain = linkDomain(a.attr("href"))
            // Never the label alone: a link always says where it goes, or that it can't be told.
            val where = domain ?: "link"
            val shown = if (label.isEmpty() || label.equals(where, ignoreCase = true)) "($where)" else "$label ($where)"
            a.replaceWith(TextNode(shown))
        }
        val out = StringBuilder()
        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                when (node) {
                    is TextNode -> out.append(node.text())
                    is Element -> when {
                        node.normalName() == "br" || node.normalName() in BLOCKS -> out.append('\n')
                        // Table cells stay apart: "Total | $123.45", one row a line.
                        node.normalName() in CELLS && node.elementSiblingIndex() > 0 -> out.append(" | ")
                    }
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node is Element && node.normalName() in BLOCKS) out.append('\n')
            }
        }, body)
        return out.toString()
            .lines()
            .joinToString("\n") { it.replace(Regex("[ \\t\\u00a0]+"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * Where [href] goes, as an ASCII host without `www.`: a non-ASCII host shows as its punycode
     * (`xn--…`), so a lookalike (a Cyrillic "а" in paypal) can't pass for the real name. "email" for
     * mailto; null when it can't be told.
     */
    internal fun linkDomain(href: String): String? {
        val trimmed = href.trim()
        if (trimmed.startsWith("mailto:", ignoreCase = true)) return "email"
        val authority = try {
            val uri = URI(trimmed)
            // java.net.URI gives no host for a non-ASCII or underscore name: its authority still has it.
            uri.host ?: uri.rawAuthority
        } catch (e: URISyntaxException) {
            // A sloppy href (a space, a stray bracket): its host is still what follows the scheme.
            trimmed.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        }?.takeIf { it.isNotBlank() } ?: return null
        val host = authority.substringAfterLast('@').let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }
        val ascii = try {
            IDN.toASCII(host, IDN.ALLOW_UNASSIGNED)
        } catch (e: IllegalArgumentException) {
            // Not a host name at all: the caller shows "(link)".
            return null
        }
        return ascii.lowercase().removePrefix("www.").takeIf { it.isNotBlank() }
    }
}

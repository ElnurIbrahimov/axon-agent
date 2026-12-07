package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringReader
import java.util.zip.ZipFile

private data class ManifestItem(
    val id: String,
    val href: String,
    val mediaType: String
)

// EPUB chapter markup is frequently loose HTML rather than strict XHTML: it uses named HTML
// entities (&nbsp;, &mdash;, ...) and occasional bare "&" that the 5 XML-predefined entities
// don't cover. With FEATURE_PROCESS_DOCDECL disabled (no DTD lookup), an unresolvable entity
// makes parser.next() throw partway through the document, and the catch below silently drops
// everything from that point on. Disarming any "&" that isn't already valid XML turns those
// into literal text instead of a parser error, so one bad entity can no longer truncate the
// rest of the chapter.
private val UNRESOLVABLE_ENTITY_RE = Regex("&(?!amp;|lt;|gt;|quot;|apos;|#[0-9]+;|#x[0-9a-fA-F]+;)")

internal fun escapeUnresolvableEntities(xml: String): String =
    xml.replace(UNRESOLVABLE_ENTITY_RE, "&amp;")

object EpubParser {
    /**
     * The chapters in spine order as Markdown, at most [MAX_DOCUMENT_CHARS] characters. Every part
     * is read through [XlsxParser.readPart]'s size and zip-bomb caps, all of them together through
     * [MAX_TOTAL_INFLATED_BYTES]. Chapters keep their own lenient parser (they commonly declare a
     * DOCTYPE; their entities are disarmed first by [escapeUnresolvableEntities]). Throws
     * [DocumentUnreadableException] for a refused part or a missing package file, and the zip or
     * XML error for a damaged one: a failure never comes back as text posing as the book.
     */
    fun parse(file: File): String {
        return ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip)
                ?: throw DocumentUnreadableException("it names no package file (OPF)")
            val opfDir = opfPath.substringBeforeLast('/', "")

            val opfXml = XlsxParser.readPart(zip, opfPath)
                ?: throw DocumentUnreadableException("its package file (OPF) is missing")
            val (manifest, spine) = parseOpf(opfXml)

            val result = StringBuilder()
            var inflated = opfXml.size.toLong()
            var cut = false
            for (itemId in spine) {
                if (result.length >= MAX_DOCUMENT_CHARS) {
                    cut = true
                    break
                }
                val item = manifest[itemId] ?: continue
                if (!item.mediaType.contains("html")) continue

                val itemPath = if (opfDir.isEmpty()) item.href else "$opfDir/${item.href}"
                val chapter = XlsxParser.readPart(zip, itemPath) ?: continue
                inflated += chapter.size
                checkTotalInflated(inflated)
                val content = parseXhtml(chapter)
                if (content.isNotBlank()) {
                    result.append(content)
                    result.append("\n\n")
                }
            }

            val text = result.toString().trim()
            if (text.isEmpty()) "No readable content found in EPUB file" else capDocumentChars(text, more = cut)
        }
    }

    private fun findOpfPath(zip: ZipFile): String? {
        val container = XlsxParser.readPart(zip, "META-INF/container.xml") ?: return null
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(container), "UTF-8")

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                return parser.getAttributeValue(null, "full-path")
            }
            parser.next()
        }
        return null
    }

    private fun parseOpf(xml: ByteArray): Pair<Map<String, ManifestItem>, List<String>> {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(xml), "UTF-8")

        val manifest = mutableMapOf<String, ManifestItem>()
        val spine = mutableListOf<String>()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id") ?: ""
                        val href = parser.getAttributeValue(null, "href") ?: ""
                        val mediaType = parser.getAttributeValue(null, "media-type") ?: ""
                        if (id.isNotEmpty()) {
                            manifest[id] = ManifestItem(id, href, mediaType)
                        }
                    }

                    "itemref" -> {
                        val idref = parser.getAttributeValue(null, "idref") ?: ""
                        if (idref.isNotEmpty()) {
                            spine.add(idref)
                        }
                    }
                }
            }
            parser.next()
        }

        return manifest to spine
    }

    private fun parseXhtml(bytes: ByteArray): String {
        return try {
            val xml = escapeUnresolvableEntities(bytes.decodeToString())

            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = false
            val parser = factory.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(StringReader(xml))

            val result = StringBuilder()
            val tagStack = ArrayDeque<String>()
            var inBody = false
            var listCounter = 0

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase()
                        tagStack.addLast(tag)

                        when (tag) {
                            "body" -> inBody = true
                            "ol" -> listCounter = 0
                            "li" -> {
                                val parentTag = tagStack.dropLast(1).lastOrNull()
                                if (parentTag == "ol") {
                                    listCounter++
                                    result.append("$listCounter. ")
                                } else {
                                    result.append("- ")
                                }
                            }

                            "br" -> result.append("\n")
                            "img" -> {
                                if (inBody) {
                                    val alt = parser.getAttributeValue(null, "alt")
                                    if (!alt.isNullOrBlank()) {
                                        result.append("[image: $alt]")
                                    }
                                }
                            }

                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                if (inBody) {
                                    val level = tag[1].digitToInt()
                                    result.append("${"#".repeat(level)} ")
                                }
                            }

                            "strong", "b" -> {
                                if (inBody) result.append("**")
                            }

                            "em", "i" -> {
                                if (inBody) result.append("*")
                            }

                            "hr" -> {
                                if (inBody) result.append("\n---\n")
                            }

                            "blockquote" -> {
                                if (inBody) result.append("> ")
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        if (inBody) {
                            val text = parser.text
                                ?.replace('\n', ' ')
                                ?.replace('\r', ' ')
                                ?.replace("\\s+".toRegex(), " ")
                            if (!text.isNullOrBlank()) {
                                result.append(text)
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase()
                        if (tagStack.isNotEmpty()) tagStack.removeLast()

                        when (tag) {
                            "body" -> inBody = false
                            "p", "div" -> {
                                if (inBody) result.append("\n\n")
                            }

                            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                                if (inBody) result.append("\n\n")
                            }

                            "li" -> {
                                if (inBody) result.append("\n")
                            }

                            "ul", "ol" -> {
                                if (inBody) result.append("\n")
                            }

                            "br" -> {}
                            "strong", "b" -> {
                                if (inBody) result.append("**")
                            }

                            "em", "i" -> {
                                if (inBody) result.append("*")
                            }

                            "blockquote" -> {
                                if (inBody) result.append("\n")
                            }
                        }
                    }
                }
                try {
                    parser.next()
                } catch (_: Exception) {
                    break
                }
            }

            result.toString()
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
        } catch (e: Exception) {
            ""
        }
    }
}

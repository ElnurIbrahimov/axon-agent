package me.rerere.document

import android.util.Log
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.zip.ZipFile

private const val TAG = "PptxParser"

private data class SlideContent(
    val slideNumber: Int,
    val content: String,
    val notes: String = ""
)

object PptxParser {
    /**
     * The slides (and their speaker notes) as Markdown, at most [MAX_DOCUMENT_CHARS] characters.
     * Every part is read through [XlsxParser.readPart]'s size and zip-bomb caps, all of them
     * together through [MAX_TOTAL_INFLATED_BYTES], and parsed with no DOCTYPE allowed. Throws
     * [DocumentUnreadableException] for a refused part, and the zip error for a damaged file;
     * a single malformed slide keeps a bracketed note and the others are still read.
     */
    fun parse(file: File): String {
        return ZipFile(file).use { zipFile ->
            val slides = mutableListOf<SlideContent>()

            // Find all slide XML files and sort them by number
            val slideEntries = zipFile.entries().toList()
                .filter { it.name.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
                .sortedBy { entry ->
                    // "ppt/slides/slide12.xml" -> 12 (the folder name holds "slide" too).
                    entry.name.substringAfterLast("/slide").substringBefore(".xml").toIntOrNull() ?: 0
                }

            if (slideEntries.isEmpty()) {
                return "No slides found in PPTX file"
            }

            var chars = 0L
            var inflated = 0L
            var cut = false
            for ((index, entry) in slideEntries.withIndex()) {
                if (chars >= MAX_DOCUMENT_CHARS) {
                    cut = true
                    break
                }
                val slideNumber = index + 1
                val slideXml = XlsxParser.readPart(zipFile, entry.name) ?: continue
                // Try to get notes for this slide
                val notesXml = XlsxParser.readPart(zipFile, "ppt/notesSlides/notesSlide${slideNumber}.xml")
                inflated += slideXml.size + (notesXml?.size ?: 0)
                checkTotalInflated(inflated)

                val slideContent = parseSlideXml(slideXml)
                val notes = notesXml?.let(::parseNotesXml).orEmpty()
                slides.add(SlideContent(slideNumber, slideContent, notes))
                chars += slideContent.length + notes.length
            }

            capDocumentChars(formatOutput(slides), more = cut)
        }
    }

    private fun formatOutput(slides: List<SlideContent>): String {
        val result = StringBuilder()

        slides.forEach { slide ->
            result.append("## Slide ${slide.slideNumber}\n\n")
            result.append(slide.content)

            if (slide.notes.isNotBlank()) {
                result.append("\n### Speaker Notes\n\n")
                result.append(slide.notes)
            }

            result.append("\n")
        }

        return result.toString().trim()
    }

    private fun parseSlideXml(xml: ByteArray): String {
        return try {
            val parser = XlsxParser.newParser(xml)

            val result = StringBuilder()

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "sp" -> processShape(parser, result)  // Text box/shape
                            "graphicFrame" -> processGraphicFrame(parser, result)  // Table
                        }
                    }
                }
                parser.next()
            }

            result.toString()
        } catch (e: DocumentUnreadableException) {
            // A DOCTYPE refuses the whole file, not just this slide.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a slide could not be parsed", e)
            "[This slide could not be read.]\n"
        }
    }

    private fun processShape(parser: XmlPullParser, result: StringBuilder) {
        val shapeStartDepth = parser.depth
        val textContent = StringBuilder()
        var hasBullet = false
        var bulletLevel = 0
        var isNumbered = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "p" -> {
                            // Start of paragraph - check for bullet/numbering
                            val paragraphInfo = processParagraph(parser, textContent)
                            hasBullet = paragraphInfo.first
                            bulletLevel = paragraphInfo.second
                            isNumbered = paragraphInfo.third
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "sp" && parser.depth == shapeStartDepth) {
                        break
                    }
                }
            }
        }

        val text = textContent.toString().trim()
        if (text.isNotBlank()) {
            result.append(text)
            result.append("\n\n")
        }
    }

    private fun processParagraph(parser: XmlPullParser, result: StringBuilder): Triple<Boolean, Int, Boolean> {
        val paragraphStartDepth = parser.depth
        val paragraphText = StringBuilder()
        var hasBullet = false
        var bulletLevel = 0
        var isNumbered = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "pPr" -> {
                            // Paragraph properties - check for bullets
                            val bulletInfo = extractBulletInfo(parser)
                            hasBullet = bulletInfo.first
                            bulletLevel = bulletInfo.second
                            isNumbered = bulletInfo.third
                        }

                        "r" -> {
                            // Text run
                            extractTextRun(parser, paragraphText)
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "p" && parser.depth == paragraphStartDepth) {
                        break
                    }
                }
            }
        }

        val text = paragraphText.toString().trim()
        if (text.isNotBlank()) {
            if (hasBullet) {
                val indent = "  ".repeat(bulletLevel)
                val marker = if (isNumbered) "1. " else "- "
                result.append("$indent$marker$text\n")
            } else {
                result.append("$text\n")
            }
        }

        return Triple(hasBullet, bulletLevel, isNumbered)
    }

    private fun extractBulletInfo(parser: XmlPullParser): Triple<Boolean, Int, Boolean> {
        val pPrStartDepth = parser.depth
        // OOXML's <a:pPr> carries the paragraph's indentation level as its own "lvl"
        // attribute, not as a child element, so it must be read here while the parser is
        // still positioned at the pPr start tag itself (before the loop below advances past
        // it). A previous version looked for a child element named "lvl", which pptx never
        // emits, so the level was always 0.
        var hasBullet = false
        var level = parser.getAttributeValue(null, "lvl")?.toIntOrNull() ?: 0
        var isNumbered = false

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "buChar" -> {
                            hasBullet = true
                            isNumbered = false
                        }

                        "buAutoNum" -> {
                            hasBullet = true
                            isNumbered = true
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "pPr" && parser.depth == pPrStartDepth) {
                        break
                    }
                }
            }
        }

        return Triple(hasBullet, level, isNumbered)
    }

    private fun extractTextRun(parser: XmlPullParser, result: StringBuilder) {
        val runStartDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") {
                        parser.next()
                        if (parser.eventType == XmlPullParser.TEXT) {
                            result.append(parser.text ?: "")
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "r" && parser.depth == runStartDepth) {
                        break
                    }
                }
            }
        }
    }

    private fun processGraphicFrame(parser: XmlPullParser, result: StringBuilder) {
        val frameStartDepth = parser.depth

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tbl") {
                        processTable(parser, result)
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "graphicFrame" && parser.depth == frameStartDepth) {
                        break
                    }
                }
            }
        }
    }

    private fun processTable(parser: XmlPullParser, result: StringBuilder) {
        val tableStartDepth = parser.depth
        val rows = mutableListOf<List<String>>()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tr") {
                        val cells = extractTableRow(parser)
                        if (cells.isNotEmpty()) {
                            rows.add(cells)
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "tbl" && parser.depth == tableStartDepth) {
                        break
                    }
                }
            }
        }

        // Convert to markdown table
        if (rows.isNotEmpty()) {
            val maxCols = rows.maxOfOrNull { it.size } ?: 0

            for ((index, row) in rows.withIndex()) {
                result.append("| ")
                for (colIndex in 0 until maxCols) {
                    val cellContent = if (colIndex < row.size) row[colIndex] else ""
                    result.append("$cellContent | ")
                }
                result.append("\n")

                // Add separator after first row (header)
                if (index == 0) {
                    result.append("| ")
                    repeat(maxCols) {
                        result.append("--- | ")
                    }
                    result.append("\n")
                }
            }
            result.append("\n")
        }
    }

    private fun extractTableRow(parser: XmlPullParser): List<String> {
        val rowStartDepth = parser.depth
        val cells = mutableListOf<String>()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "tc") {
                        val cellText = extractTableCell(parser)
                        cells.add(cellText)
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "tr" && parser.depth == rowStartDepth) {
                        break
                    }
                }
            }
        }

        return cells
    }

    private fun extractTableCell(parser: XmlPullParser): String {
        val cellStartDepth = parser.depth
        val result = StringBuilder()

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") {
                        parser.next()
                        if (parser.eventType == XmlPullParser.TEXT) {
                            if (result.isNotEmpty()) {
                                result.append(" ")
                            }
                            result.append(parser.text ?: "")
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "tc" && parser.depth == cellStartDepth) {
                        break
                    }
                }
            }
        }

        return result.toString().trim()
    }

    private fun parseNotesXml(xml: ByteArray): String {
        return try {
            val parser = XlsxParser.newParser(xml)

            val result = StringBuilder()
            var inNotesShape = false

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "sp" -> {
                                // isNotesTextShape scans forward looking for <p:ph>, so the
                                // parser is no longer positioned at "sp" by the time it
                                // returns. Capture this shape's own depth first so
                                // extractShapeText's end-of-shape check has the right
                                // boundary instead of the deeper depth of wherever the scan
                                // stopped.
                                val shapeDepth = parser.depth
                                inNotesShape = isNotesTextShape(parser)
                                if (inNotesShape) {
                                    extractShapeText(parser, result, shapeDepth)
                                }
                            }
                        }
                    }
                }
                parser.next()
            }

            result.toString().trim()
        } catch (e: DocumentUnreadableException) {
            // A DOCTYPE refuses the whole file, not just these notes.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "speaker notes could not be parsed", e)
            ""
        }
    }

    private fun isNotesTextShape(parser: XmlPullParser): Boolean {
        // Notes text typically has ph type="body"
        val currentDepth = parser.depth
        val originalPosition = parser

        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "ph") {
                        val type = parser.getAttributeValue(null, "type")
                        return type == "body"
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.depth <= currentDepth) {
                        return false
                    }
                }
            }
        }
        return false
    }

    private fun extractShapeText(parser: XmlPullParser, result: StringBuilder, shapeStartDepth: Int) {
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") {
                        parser.next()
                        if (parser.eventType == XmlPullParser.TEXT) {
                            result.append(parser.text ?: "")
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "sp" && parser.depth == shapeStartDepth) {
                        break
                    }
                    if (parser.name == "p") {
                        result.append("\n")
                    }
                }
            }
        }
    }
}

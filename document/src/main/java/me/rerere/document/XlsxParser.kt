package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** An xlsx part refused for its size or its compression ratio (a zip bomb). */
class XlsxTooLargeException(message: String) : IOException(message)

/** An xlsx part refused for what it declares: a DOCTYPE (entity expansion), which OOXML never has. */
class XlsxRefusedException(message: String) : IOException(message)

/**
 * An .xlsx workbook as Markdown: one table per sheet, first row as the header. Cells show what
 * Excel last calculated (a formula's cached value), shared strings resolved, dates (by the cell's
 * number format) as ISO dates. Bounded: [MAX_SHEETS] sheets, [MAX_ROWS] rows and [MAX_COLUMNS]
 * columns each, [MAX_CHARS] characters in all; every zip part is read through a cap of
 * [MAX_ENTRY_BYTES] and a [MAX_COMPRESSION_RATIO] inflate ratio, so a zip bomb stops early.
 */
object XlsxParser {
    const val MAX_SHEETS = 20
    const val MAX_ROWS = 500
    const val MAX_COLUMNS = 30
    const val MAX_CHARS = 64_000
    const val MAX_ENTRY_BYTES = 20L * 1024 * 1024
    const val MAX_COMPRESSION_RATIO = 100L

    /** Below this many inflated bytes the ratio is not checked (small parts compress very well). */
    private const val RATIO_GRACE_BYTES = 1L * 1024 * 1024
    private const val MAX_CELL_CHARS = 500

    fun parse(file: File): String = try {
        ZipFile(file).use { zip -> parseWorkbook(zip) }
    } catch (e: XlsxTooLargeException) {
        "[This spreadsheet was not read: ${e.message}]"
    } catch (e: XlsxRefusedException) {
        "[This spreadsheet was not read: ${e.message}]"
    } catch (e: Exception) {
        "Error parsing XLSX file: ${e.message}"
    }

    private data class SheetRef(val name: String, val path: String, val hidden: Boolean)

    private class Styles(val dateStyles: Set<Int>, val percentStyles: Set<Int>, val dateFormats: Map<Int, String>)

    private fun parseWorkbook(zip: ZipFile): String {
        val workbookXml = readPart(zip, "xl/workbook.xml")
        val rels = readPart(zip, "xl/_rels/workbook.xml.rels")?.let(::parseRelationships).orEmpty()
        var date1904 = false
        val sheets = mutableListOf<SheetRef>()
        if (workbookXml != null) {
            forEachStartTag(workbookXml) { parser ->
                when (parser.name) {
                    "workbookPr" -> date1904 = parser.attr("date1904").let { it == "1" || it == "true" }
                    "sheet" -> {
                        val name = parser.attr("name") ?: "Sheet${sheets.size + 1}"
                        val relId = parser.attrNs("id")
                        val target = relId?.let { rels[it] }
                        val path = target?.let(::resolvePartPath) ?: "xl/worksheets/sheet${sheets.size + 1}.xml"
                        sheets += SheetRef(name, path, parser.attr("state").let { it == "hidden" || it == "veryHidden" })
                    }
                }
            }
        }
        if (sheets.isEmpty()) {
            zip.entries().toList()
                .map { it.name }
                .filter { SHEET_ENTRY.matches(it) }
                .sortedBy { it.substringAfter("sheet").substringBefore(".xml").toIntOrNull() ?: 0 }
                .forEachIndexed { i, path -> sheets += SheetRef("Sheet${i + 1}", path, false) }
        }
        if (sheets.isEmpty()) return "No sheets found in XLSX file"

        val sharedStrings = readPart(zip, "xl/sharedStrings.xml")?.let(::parseSharedStrings).orEmpty()
        val styles = readPart(zip, "xl/styles.xml")?.let(::parseStyles) ?: Styles(emptySet(), emptySet(), emptyMap())

        val out = StringBuilder()
        for ((index, sheet) in sheets.take(MAX_SHEETS).withIndex()) {
            if (out.length >= MAX_CHARS) break
            if (index > 0) out.append("\n")
            out.append("## Sheet: ").append(sheet.name)
            if (sheet.hidden) out.append(" (hidden)")
            out.append("\n\n")
            val xml = readPart(zip, sheet.path)
            if (xml == null) {
                out.append("(sheet data not found)\n")
                continue
            }
            appendSheet(xml, sharedStrings, styles, date1904, out)
        }
        if (sheets.size > MAX_SHEETS) {
            out.append("\n[Only the first $MAX_SHEETS of ${sheets.size} sheets are shown.]\n")
        }
        if (out.length > MAX_CHARS) {
            out.setLength(MAX_CHARS)
            out.append("\n[truncated: the spreadsheet text is longer than $MAX_CHARS characters]")
        }
        return out.toString().trim()
    }

    private fun appendSheet(
        xml: ByteArray,
        sharedStrings: List<String>,
        styles: Styles,
        date1904: Boolean,
        out: StringBuilder,
    ) {
        val rows = mutableListOf<Array<String?>>()
        var moreRows = false
        var moreColumns = false
        var widest = 0
        val parser = newParser(xml)
        var row: Array<String?>? = null
        var cellColumn = -1
        var cellType: String? = null
        var cellStyle = -1
        var value: String? = null
        val inline = StringBuilder()
        var inInline = false
        var inPhonetic = false
        var nextColumn = 0
        loop@ while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "row" -> {
                        if (rows.size >= MAX_ROWS) {
                            moreRows = true
                            break@loop
                        }
                        row = arrayOfNulls(MAX_COLUMNS)
                        nextColumn = 0
                    }
                    "c" -> {
                        cellColumn = parser.attr("r")?.let(::columnIndex) ?: nextColumn
                        nextColumn = cellColumn + 1
                        cellType = parser.attr("t")
                        cellStyle = parser.attr("s")?.toIntOrNull() ?: -1
                        value = null
                        inline.setLength(0)
                    }
                    "v" -> value = parser.nextText()
                    "is" -> inInline = true
                    "rPh" -> inPhonetic = true
                    "t" -> if (inInline && !inPhonetic) inline.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "is" -> inInline = false
                    "rPh" -> inPhonetic = false
                    "c" -> {
                        val current = row
                        if (current != null && cellColumn >= 0) {
                            val text = cellText(cellType, value, inline.toString(), cellStyle, sharedStrings, styles, date1904)
                            if (!text.isNullOrEmpty()) {
                                if (cellColumn < MAX_COLUMNS) {
                                    current[cellColumn] = text
                                    widest = maxOf(widest, cellColumn + 1)
                                } else {
                                    moreColumns = true
                                }
                            }
                        }
                    }
                    "row" -> {
                        val current = row
                        if (current != null && current.any { !it.isNullOrEmpty() }) rows += current
                        row = null
                    }
                    "sheetData" -> break@loop
                }
            }
            parser.next()
        }
        if (rows.isEmpty() || widest == 0) {
            out.append("(empty sheet)\n")
            return
        }
        for ((i, r) in rows.withIndex()) {
            out.append('|')
            for (c in 0 until widest) out.append(' ').append(markdownCell(r[c])).append(" |")
            out.append('\n')
            if (i == 0) {
                out.append('|')
                repeat(widest) { out.append(" --- |") }
                out.append('\n')
            }
            if (out.length > MAX_CHARS) return
        }
        if (moreRows) out.append("\n[Only the first $MAX_ROWS rows of this sheet are shown.]\n")
        if (moreColumns) out.append("\n[Only the first $MAX_COLUMNS columns of this sheet are shown.]\n")
    }

    private fun cellText(
        type: String?,
        value: String?,
        inline: String,
        style: Int,
        sharedStrings: List<String>,
        styles: Styles,
        date1904: Boolean,
    ): String? = when (type) {
        "s" -> value?.trim()?.toIntOrNull()?.let { sharedStrings.getOrNull(it) }
        "inlineStr" -> inline
        "str", "e" -> value
        "b" -> when (value?.trim()) {
            "1" -> "TRUE"
            "0" -> "FALSE"
            else -> value
        }
        "d" -> value
        else -> value?.trim()?.let { raw ->
            val number = raw.toDoubleOrNull()
            when {
                number == null || !number.isFinite() -> raw
                style in styles.dateStyles -> excelSerialToText(number, styles.dateFormats[style].orEmpty(), date1904) ?: raw
                style in styles.percentStyles -> formatNumber(BigDecimal(raw).movePointRight(2).toPlainString()) + "%"
                else -> formatNumber(raw)
            }
        }
    }

    /** Up to 15 significant digits (Excel's own precision): `0.30000000000000004` reads `0.3`. */
    private fun formatNumber(raw: String): String = try {
        val decimal = BigDecimal(raw).round(MathContext(15)).stripTrailingZeros()
        if (decimal.scale() > 20 || decimal.scale() < -20) raw else decimal.toPlainString()
    } catch (_: NumberFormatException) {
        raw
    }

    /**
     * A date/time serial as text, shaped by [formatCode]: `2024-03-15`, `2024-03-15 09:30`,
     * `09:30:00`. Null when the serial is out of range. The 1900 system counts the 29 Feb 1900
     * Lotus kept (serial 60), so dates before March 1900 are a day off without the correction.
     */
    fun excelSerialToText(serial: Double, formatCode: String, date1904: Boolean): String? {
        if (serial < 0 || serial > 2_958_465.0) return null
        val code = stripLiterals(formatCode).lowercase()
        val hasDate = code.contains('y') || code.contains('d') || (code.contains('m') && !code.contains('h') && !code.contains('s'))
        val hasTime = code.contains('h') || code.contains('s')
        val hasSeconds = code.contains('s')
        val days = kotlin.math.floor(serial).toLong()
        var seconds = Math.round((serial - days) * 86_400.0)
        var dayCount = days
        if (seconds >= 86_400) {
            seconds -= 86_400
            dayCount += 1
        }
        val dateText = when {
            date1904 -> LocalDate.of(1904, 1, 1).plusDays(dayCount).toString()
            dayCount == 60L -> "1900-02-29"
            dayCount < 60 -> LocalDate.of(1899, 12, 31).plusDays(dayCount).toString()
            else -> LocalDate.of(1899, 12, 30).plusDays(dayCount).toString()
        }
        val time = LocalDateTime.of(2000, 1, 1, 0, 0).plusSeconds(seconds)
        val timeText = if (hasSeconds) "%02d:%02d:%02d".format(time.hour, time.minute, time.second)
        else "%02d:%02d".format(time.hour, time.minute)
        return when {
            hasDate && hasTime -> "$dateText $timeText"
            hasTime && !hasDate -> timeText
            else -> dateText
        }
    }

    private fun markdownCell(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val flat = text.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace("|", "\\|").trim()
        return if (flat.length > MAX_CELL_CHARS) flat.take(MAX_CELL_CHARS) + "…" else flat
    }

    private fun parseSharedStrings(xml: ByteArray): List<String> {
        val strings = ArrayList<String>()
        val parser = newParser(xml)
        val current = StringBuilder()
        var inPhonetic = false
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "si" -> current.setLength(0)
                    "rPh" -> inPhonetic = true
                    "t" -> if (!inPhonetic && current.length < MAX_CELL_CHARS * 2) current.append(parser.nextText())
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "rPh" -> inPhonetic = false
                    "si" -> strings += current.toString()
                }
            }
            parser.next()
        }
        return strings
    }

    private fun parseStyles(xml: ByteArray): Styles {
        val customFormats = HashMap<Int, String>()
        val xfFormats = ArrayList<Int>()
        var inCellXfs = false
        forEachTag(xml) { parser, start ->
            if (start) {
                when (parser.name) {
                    "numFmt" -> {
                        val id = parser.attr("numFmtId")?.toIntOrNull()
                        val code = parser.attr("formatCode")
                        if (id != null && code != null) customFormats[id] = code
                    }
                    "cellXfs" -> inCellXfs = true
                    "xf" -> if (inCellXfs) xfFormats += parser.attr("numFmtId")?.toIntOrNull() ?: 0
                }
            } else if (parser.name == "cellXfs") {
                inCellXfs = false
            }
        }
        val dates = HashSet<Int>()
        val percents = HashSet<Int>()
        val dateFormats = HashMap<Int, String>()
        xfFormats.forEachIndexed { style, formatId ->
            val code = customFormats[formatId] ?: BUILT_IN_DATE_FORMATS[formatId]
            when {
                code != null && isDateFormat(code) -> {
                    dates += style
                    dateFormats[style] = code
                }
                formatId == 9 || formatId == 10 || (code != null && stripLiterals(code).contains('%')) -> percents += style
            }
        }
        return Styles(dates, percents, dateFormats)
    }

    private fun isDateFormat(code: String): Boolean {
        val bare = stripLiterals(code).lowercase()
        return bare.any { it == 'y' || it == 'd' || it == 'h' || it == 's' } ||
            (bare.contains('m') && !bare.contains('0') && !bare.contains('#'))
    }

    /** A format code without its quoted text, escaped characters and [colour]/[$-locale] parts. */
    private fun stripLiterals(code: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < code.length) {
            val ch = code[i]
            when {
                ch == '"' -> {
                    val end = code.indexOf('"', i + 1)
                    i = if (end < 0) code.length else end + 1
                    continue
                }
                ch == '\\' || ch == '_' || ch == '*' -> {
                    i += 2
                    continue
                }
                ch == '[' -> {
                    val end = code.indexOf(']', i + 1)
                    val inner = if (end < 0) "" else code.substring(i + 1, end).lowercase()
                    // [h], [mm], [ss] are elapsed-time parts; [Red] and [$-409] are not.
                    if (inner.isNotEmpty() && inner.all { it == 'h' || it == 'm' || it == 's' }) sb.append(inner)
                    i = if (end < 0) code.length else end + 1
                    continue
                }
                ch == ';' -> break
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun parseRelationships(xml: ByteArray): Map<String, String> {
        val map = HashMap<String, String>()
        forEachStartTag(xml) { parser ->
            if (parser.name == "Relationship") {
                val id = parser.attr("Id")
                val target = parser.attr("Target")
                if (id != null && target != null) map[id] = target
            }
        }
        return map
    }

    private fun resolvePartPath(target: String): String {
        val raw = if (target.startsWith("/")) target.removePrefix("/") else "xl/$target"
        val parts = ArrayDeque<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(segment)
            }
        }
        return parts.joinToString("/")
    }

    /** "C12" -> 2; null for a reference that has no column letters. */
    private fun columnIndex(reference: String): Int? {
        var column = 0
        var letters = 0
        for (ch in reference) {
            val upper = ch.uppercaseChar()
            if (upper in 'A'..'Z') {
                column = column * 26 + (upper - 'A' + 1)
                letters++
                if (letters > 3) return null
            } else {
                break
            }
        }
        return if (letters == 0) null else column - 1
    }

    /**
     * One zip part, inflated through the caps: refused when it declares or reaches more than
     * [MAX_ENTRY_BYTES], or inflates past [MAX_COMPRESSION_RATIO] times its compressed size.
     * Null when the workbook has no such part.
     */
    private fun readPart(zip: ZipFile, name: String): ByteArray? {
        val entry: ZipEntry = zip.getEntry(name) ?: return null
        if (entry.size > MAX_ENTRY_BYTES) throw XlsxTooLargeException("$name is larger than ${MAX_ENTRY_BYTES / 1024 / 1024} MB")
        val compressed = entry.compressedSize
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_ENTRY_BYTES) {
                    throw XlsxTooLargeException("$name inflates past ${MAX_ENTRY_BYTES / 1024 / 1024} MB")
                }
                if (compressed > 0 && total > RATIO_GRACE_BYTES && total > compressed * MAX_COMPRESSION_RATIO) {
                    throw XlsxTooLargeException("$name inflates more than $MAX_COMPRESSION_RATIO times its packed size (a zip bomb?)")
                }
                out.write(buffer, 0, n)
            }
        }
        return out.toByteArray()
    }

    /**
     * A namespace-aware parser over [xml] that never processes a DTD. A part that declares a
     * DOCTYPE (OOXML never does; it is how entity expansion, a billion laughs, gets in) is refused
     * before its root element, so no entity is ever expanded.
     */
    private fun newParser(xml: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        val prolog = factory.newPullParser().apply { setInput(ByteArrayInputStream(xml), "UTF-8") }
        while (true) {
            when (prolog.nextToken()) {
                XmlPullParser.DOCDECL -> throw XlsxRefusedException("a part declares a DOCTYPE, which a real workbook never does")
                XmlPullParser.START_TAG, XmlPullParser.END_DOCUMENT -> break
            }
        }
        return factory.newPullParser().apply { setInput(ByteArrayInputStream(xml), "UTF-8") }
    }

    private inline fun forEachStartTag(xml: ByteArray, block: (XmlPullParser) -> Unit) {
        forEachTag(xml) { parser, start -> if (start) block(parser) }
    }

    private inline fun forEachTag(xml: ByteArray, block: (XmlPullParser, Boolean) -> Unit) {
        val parser = newParser(xml)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> block(parser, true)
                XmlPullParser.END_TAG -> block(parser, false)
            }
            parser.next()
        }
    }

    private fun XmlPullParser.attr(name: String): String? = getAttributeValue(null, name)

    /** An attribute in any namespace (the sheet's `r:id`). */
    private fun XmlPullParser.attrNs(name: String): String? {
        for (i in 0 until attributeCount) if (getAttributeName(i) == name) return getAttributeValue(i)
        return null
    }

    private val SHEET_ENTRY = Regex("xl/worksheets/sheet\\d+\\.xml")

    /** Excel's built-in number formats that are dates or times (ids without a numFmt entry). */
    private val BUILT_IN_DATE_FORMATS = mapOf(
        14 to "yyyy-mm-dd", 15 to "d-mmm-yy", 16 to "d-mmm", 17 to "mmm-yy",
        18 to "h:mm AM/PM", 19 to "h:mm:ss AM/PM", 20 to "h:mm", 21 to "h:mm:ss", 22 to "yyyy-mm-dd h:mm",
        45 to "mm:ss", 46 to "[h]:mm:ss", 47 to "mm:ss.0",
    )
}

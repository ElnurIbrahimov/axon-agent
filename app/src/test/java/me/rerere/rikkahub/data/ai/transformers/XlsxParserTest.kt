package me.rerere.rikkahub.data.ai.transformers

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.document.DocumentUnreadableException
import me.rerere.document.XlsxParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * D1: an attached .xlsx is read as Markdown tables (it used to reach the model as up to 200K
 * characters of zip bytes); old binary Office files get a message instead of their bytes.
 * Robolectric for the XmlPull parser the document module uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class XlsxParserTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `shared strings, inline strings, numbers and booleans read as cells`() {
        val file = workbook(
            sheets = listOf(
                "Budget" to sheet(
                    row(1, cell("A1", "0", type = "s"), cell("B1", "1", type = "s"), cell("C1", "2", type = "s")),
                    row(2, cell("A2", "3", type = "s"), cell("B2", "0.30000000000000004"), cell("C2", "1", type = "b")),
                    row(3, inline("A3", "Inline | pipe"), cell("B3", "42"), cell("C3", "0", type = "b")),
                ),
            ),
            sharedStrings = listOf("Item", "Cost", "Paid", "Qəhvə və çay"),
        )

        val text = XlsxParser.parse(file)

        assertTrue(text, text.contains("## Sheet: Budget"))
        assertTrue(text, text.contains("| Item | Cost | Paid |"))
        assertTrue(text, text.contains("| --- | --- | --- |"))
        assertTrue(text, text.contains("| Qəhvə və çay | 0.3 | TRUE |"))
        assertTrue(text, text.contains("| Inline \\| pipe | 42 | FALSE |"))
    }

    @Test
    fun `dates follow the cell number format`() {
        val styles = """
            <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <numFmts count="1"><numFmt numFmtId="164" formatCode="dd/mm/yyyy\ hh:mm"/></numFmts>
              <cellXfs count="4">
                <xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/><xf numFmtId="10"/>
              </cellXfs>
            </styleSheet>
        """.trimIndent()
        val file = workbook(
            sheets = listOf(
                "Log" to sheet(
                    row(1, inline("A1", "Plain"), inline("B1", "Date"), inline("C1", "Stamp"), inline("D1", "Share")),
                    row(2, cell("A2", "45366"), cell("B2", "45366", style = 1), cell("C2", "45366.5", style = 2), cell("D2", "0.125", style = 3)),
                ),
            ),
            styles = styles,
        )

        val text = XlsxParser.parse(file)

        assertTrue(text, text.contains("| 45366 | 2024-03-15 | 2024-03-15 12:00 | 12.5% |"))
    }

    @Test
    fun `two sheets each get their own table, in workbook order`() {
        val file = workbook(
            sheets = listOf(
                "First" to sheet(row(1, inline("A1", "a")), row(2, inline("A2", "1"))),
                "Second" to sheet(row(1, inline("B1", "b")), row(2, inline("B2", "2"))),
            ),
        )

        val text = XlsxParser.parse(file)

        val first = text.indexOf("## Sheet: First")
        val second = text.indexOf("## Sheet: Second")
        assertTrue(text, first >= 0 && second > first)
        // A sheet starting at column B keeps an empty A column.
        assertTrue(text, text.substring(second).contains("|  | b |"))
    }

    @Test
    fun `a sheet that declares a DOCTYPE is not read`() {
        // Fix round 1, m3: OOXML never carries a DTD; nested entities (a billion laughs) are refused
        // before anything expands.
        val entities = (2..9).joinToString("") { n -> "<!ENTITY lol$n \"" + "&lol${n - 1};".repeat(10) + "\">" }
        val evil = "<?xml version=\"1.0\"?><!DOCTYPE worksheet [<!ENTITY lol1 \"lol\">$entities]>" +
            sheet(row(1, "<c r=\"A1\" t=\"inlineStr\"><is><t>&lol9;</t></is></c>"))
        val file = workbook(sheets = listOf("Evil" to evil))

        val started = System.nanoTime()
        val refusal = refusalOf(file)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        // A refusal is thrown, never returned as text that would pose as the sheet's content.
        val message = refusal.message.orEmpty()
        assertTrue(message, message.contains("DOCTYPE"))
        assertFalse(message.contains("lollol"))
        assertTrue("stopped early, took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    private fun refusalOf(file: File): DocumentUnreadableException = try {
        XlsxParser.parse(file)
        throw AssertionError("the spreadsheet was read instead of refused")
    } catch (e: DocumentUnreadableException) {
        e
    }

    @Test
    fun xlsxZipBombCapped() {
        // 15 MB of spaces packs into a few KB: under the 20 MB cap, far past the 100x ratio.
        val ratioBomb = bomb("ratio.xlsx", megabytes = 15)
        // 40 MB: refused by size before a byte is inflated.
        val sizeBomb = bomb("size.xlsx", megabytes = 40)

        val started = System.nanoTime()
        val ratioText = refusalOf(ratioBomb).message.orEmpty()
        val sizeText = refusalOf(sizeBomb).message.orEmpty()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertTrue(ratioText, ratioText.contains("zip bomb"))
        assertTrue(sizeText, sizeText.contains("20 MB"))
        // The refusal never echoes a part name: names come from the file itself.
        assertFalse(ratioText, ratioText.contains("sheet1.xml"))
        assertFalse(sizeText, sizeText.contains("sheet1.xml"))
        assertTrue("stopped early, took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    private fun bomb(name: String, megabytes: Int): File {
        val file = temp.newFile(name)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("xl/workbook.xml"))
            zip.write(WORKBOOK_ONE_SHEET.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/_rels/workbook.xml.rels"))
            zip.write(RELS_ONE_SHEET.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write("<worksheet><sheetData>".toByteArray())
            val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
            repeat(megabytes) { zip.write(chunk) }
            zip.write("</sheetData></worksheet>".toByteArray())
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun legacyOfficeGetsMessage() = runBlocking {
        val xls = temp.newFile("Budget 2023.xls").apply { writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 1, 2, 3)) }
        val doc = temp.newFile("Letter.doc").apply { writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())) }

        val xlsText = DocumentAsPromptTransformer.readDocumentFile(xls, "application/vnd.ms-excel", xls.name)
        val docText = DocumentAsPromptTransformer.readDocumentFile(doc, "application/octet-stream", doc.name)

        assertEquals(legacyOfficeMessage("Budget 2023.xls"), xlsText)
        assertTrue(xlsText, xlsText.contains("old Office format") && xlsText.contains(".xlsx"))
        assertTrue(docText, docText.contains("old Office format") && docText.contains(".docx"))
        assertFalse(xlsText.contains('\u0000'))
    }

    @Test
    fun `an attached xlsx goes to the spreadsheet parser, by MIME type or by name`() = runBlocking {
        val file = workbook(sheets = listOf("Only" to sheet(row(1, inline("A1", "hello")))))

        val byMime = DocumentAsPromptTransformer.readDocumentFile(file, DocumentKind.XLSX.mime, "book.xlsx")
        val byName = DocumentAsPromptTransformer.readDocumentFile(file, "application/octet-stream", "book.xlsx")

        assertTrue(byMime, byMime.contains("## Sheet: Only") && byMime.contains("| hello |"))
        assertEquals(byMime, byName)
    }

    // ---- workbook builder ----

    private fun workbook(
        sheets: List<Pair<String, String>>,
        sharedStrings: List<String> = emptyList(),
        styles: String? = null,
    ): File {
        val file = temp.newFile("book-${System.nanoTime()}.xlsx")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put(
                "xl/workbook.xml",
                """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" """ +
                    """xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>""" +
                    sheets.withIndex().joinToString("") { (i, s) -> """<sheet name="${s.first}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" } +
                    "</sheets></workbook>",
            )
            put(
                "xl/_rels/workbook.xml.rels",
                """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
                    sheets.indices.joinToString("") { i ->
                        """<Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${i + 1}.xml"/>"""
                    } + "</Relationships>",
            )
            sheets.forEachIndexed { i, s -> put("xl/worksheets/sheet${i + 1}.xml", s.second) }
            if (sharedStrings.isNotEmpty()) {
                put(
                    "xl/sharedStrings.xml",
                    """<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
                        sharedStrings.joinToString("") { "<si><t>$it</t></si>" } + "</sst>",
                )
            }
            styles?.let { put("xl/styles.xml", it) }
        }
        return file
    }

    private fun sheet(vararg rows: String) =
        """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""" +
            rows.joinToString("") + "</sheetData></worksheet>"

    private fun row(index: Int, vararg cells: String) = """<row r="$index">${cells.joinToString("")}</row>"""

    private fun cell(ref: String, value: String, type: String? = null, style: Int? = null): String {
        val t = type?.let { """ t="$it"""" }.orEmpty()
        val s = style?.let { """ s="$it"""" }.orEmpty()
        return """<c r="$ref"$t$s><v>$value</v></c>"""
    }

    private fun inline(ref: String, text: String) = """<c r="$ref" t="inlineStr"><is><t>$text</t></is></c>"""

    private companion object {
        const val WORKBOOK_ONE_SHEET =
            """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Big" sheetId="1" r:id="rId1"/></sheets></workbook>"""
        const val RELS_ONE_SHEET =
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Target="worksheets/sheet1.xml"/></Relationships>"""
    }
}

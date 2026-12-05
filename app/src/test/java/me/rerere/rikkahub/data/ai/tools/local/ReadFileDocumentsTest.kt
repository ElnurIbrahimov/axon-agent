package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.DocumentText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * D2: read_file on a PDF, Word, PowerPoint, EPUB or Excel file on the phone returns its text
 * through the attachment parsers (it used to return the zip or PDF bytes as base64), capped at
 * 200K characters like an attachment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReadFileDocumentsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val realPdfText = DocumentText.pdfText

    @After
    fun restore() {
        DocumentText.pdfText = realPdfText
    }

    @Test
    fun readFileParsesDocx() {
        val docx = tmp.newFile("Report.docx")
        ZipOutputStream(FileOutputStream(docx)).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(
                ("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""" +
                    """<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Quarterly plan</w:t></w:r></w:p>""" +
                    """<w:p><w:r><w:t>Ship the Baku office move.</w:t></w:r></w:p>""" +
                    "</w:body></w:document>").toByteArray(),
            )
            zip.closeEntry()
        }

        val result = read(docx)

        assertNull(result["content_base64"])
        assertEquals("docx", result["document"]?.jsonPrimitive?.content)
        val content = result["content"]!!.jsonPrimitive.content
        assertTrue(content, content.contains("# Quarterly plan"))
        assertTrue(content, content.contains("Ship the Baku office move."))
        assertFalse(result["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun readFileParsesPdf() {
        // MuPDF is native: the PDF parser is stood in, the routing and the envelope are real.
        var parsed: File? = null
        DocumentText.pdfText = { file -> parsed = file; "---Page 1:\nInvoice 42, total 120 AZN\n" }
        val pdf = tmp.newFile("invoice.pdf").apply {
            writeBytes("%PDF-1.4\n%âãÏÓ\n1 0 obj\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(600) { 0x00 })
        }

        val result = read(pdf)

        assertNull(result["content_base64"])
        assertEquals(pdf.canonicalPath, parsed?.canonicalPath)
        assertEquals("pdf", result["document"]?.jsonPrimitive?.content)
        assertTrue(result["content"]!!.jsonPrimitive.content.contains("Invoice 42, total 120 AZN"))
    }

    @Test
    fun `a document's text is capped at 200K characters`() {
        DocumentText.pdfText = { "x".repeat(250_000) }
        val pdf = tmp.newFile("long.pdf").apply { writeBytes("%PDF-1.7\n".toByteArray()) }

        val result = read(pdf)

        val content = result["content"]!!.jsonPrimitive.content
        assertTrue(result["truncated"]!!.jsonPrimitive.boolean)
        assertTrue(content.length in 200_000..200_200)
    }

    @Test
    fun `an old Office file gets the save-as message, not its bytes`() {
        val xls = tmp.newFile("old.xls").apply { writeBytes(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0, 0)) }

        val result = read(xls)

        assertNull(result["content_base64"])
        assertTrue(result["content"]!!.jsonPrimitive.content.contains("save it as .xlsx"))
    }

    private fun read(file: File): JsonObject {
        val text = runBlocking {
            readFileTool().execute(Json.parseToJsonElement("""{"path":"${file.invariantSeparatorsPath}"}"""))
                .filterIsInstance<UIMessagePart.Text>().first().text
        }
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun aDocumentThatExpandsPastMemoryIsRefusedNotACrash() {
        DocumentText.pdfText = { throw OutOfMemoryError("inflate bomb") }
        val pdf = tmp.newFile("bomb.pdf").apply { writeText("%PDF-1.4\n") }
        val result = read(pdf)
        assertEquals("file_too_complex", result["error"]?.jsonPrimitive?.content)
    }
}

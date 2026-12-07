package me.rerere.rikkahub.data.ai.transformers

import android.app.Application
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocumentUnreadableException
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.MAX_DOCUMENT_CHARS
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.ai.tools.local.readFileTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A damaged Word, PowerPoint or e-book file used to reach the model with "Error parsing …" posing
 * as its text, and only the spreadsheet parser capped what a zip part may inflate to. Now every
 * parser throws instead of returning an error text, both readers (an attachment and read_file)
 * say what went wrong, zip bombs are refused before they inflate, and long text stops at a cap.
 * Robolectric for the XmlPull parser the document module uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocumentParserLimitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `a damaged docx is an error in both readers, not text posing as the document`() {
        val broken = tmp.newFile("Minutes.docx").apply { writeBytes("this is not a zip archive".toByteArray()) }

        val attached = attach(broken, DocumentKind.DOCX.mime)
        val read = readFile(broken)

        assertTrue(attached, attached.startsWith("[ERROR, failed to read file: Minutes.docx"))
        assertFalse(attached, attached.contains("Error parsing"))
        assertEquals("parse_failed", read["error"]?.jsonPrimitive?.content)
        assertTrue(read.toString(), read["content"] == null)
    }

    @Test
    fun `a docx without a document body is refused with the reason in both readers`() {
        val hollow = zip("Hollow.docx", "word/styles.xml" to "<w:styles xmlns:w=\"$W\"/>".toByteArray())

        val attached = attach(hollow, DocumentKind.DOCX.mime)
        val read = readFile(hollow)

        assertTrue(attached, attached.startsWith("[ERROR, failed to read file: Hollow.docx"))
        assertTrue(attached, attached.contains("no document body"))
        assertEquals("parse_failed", read["error"]?.jsonPrimitive?.content)
        assertTrue(read.toString(), read["detail"]!!.jsonPrimitive.content.contains("no document body"))
    }

    @Test
    fun `docx, pptx and epub zip bombs are refused fast`() {
        val docx = zip("Bomb.docx", "word/document.xml" to bombPart("<w:document xmlns:w=\"$W\"><w:body>", "</w:body></w:document>"))
        val pptx = zip("Bomb.pptx", "ppt/slides/slide1.xml" to bombPart("<p:sld xmlns:p=\"$P\">", "</p:sld>"))
        val epub = zip(
            "Bomb.epub",
            "META-INF/container.xml" to CONTAINER.toByteArray(),
            "OEBPS/content.opf" to OPF_ONE_CHAPTER.toByteArray(),
            "OEBPS/chapter1.xhtml" to bombPart("<html><body><p>", "</p></body></html>"),
        )

        val started = System.nanoTime()
        val refusals = listOf(
            refusalOf { DocxParser.parse(docx) },
            refusalOf { PptxParser.parse(pptx) },
            refusalOf { EpubParser.parse(epub) },
        )
        val attached = attach(docx, DocumentKind.DOCX.mime)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        refusals.forEach { assertTrue(it.message, it.message.orEmpty().contains("zip bomb")) }
        assertTrue(attached, attached.startsWith("[ERROR, failed to read file: Bomb.docx") && attached.contains("zip bomb"))
        assertTrue("stopped early, took ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun `a long docx stops at the character cap with a note`() {
        val line = "Sam wrote this line for Leonie. ".repeat(4)
        val body = (1..2_000).joinToString("") { "<w:p><w:r><w:t>$it $line</w:t></w:r></w:p>" }
        val docx = zip("Long.docx", "word/document.xml" to "<w:document xmlns:w=\"$W\"><w:body>$body</w:body></w:document>".toByteArray())

        val text = DocxParser.parse(docx)

        assertTrue(text.take(40), text.startsWith("1 Sam wrote this line"))
        assertTrue("length ${text.length}", text.length in MAX_DOCUMENT_CHARS..MAX_DOCUMENT_CHARS + 200)
        assertTrue(text.takeLast(200), text.substring(MAX_DOCUMENT_CHARS).contains("truncated"))
    }

    @Test
    fun `a small pptx with speaker notes is still read`() {
        val slide = """<p:sld xmlns:p="$P" xmlns:a="$A"><p:cSld><p:spTree><p:sp><p:txBody>""" +
            """<a:p><a:r><a:t>Launch plan by Sam</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val notes = """<p:notes xmlns:p="$P" xmlns:a="$A"><p:cSld><p:spTree><p:sp>""" +
            """<p:nvSpPr><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr>""" +
            """<p:txBody><a:p><a:r><a:t>Ask Dana about the budget</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:notes>"""
        val pptx = zip(
            "Plan.pptx",
            "ppt/slides/slide1.xml" to slide.toByteArray(),
            "ppt/notesSlides/notesSlide1.xml" to notes.toByteArray(),
        )

        val text = PptxParser.parse(pptx)

        assertTrue(text, text.contains("## Slide 1"))
        assertTrue(text, text.contains("Launch plan by Sam"))
        assertTrue(text, text.contains("### Speaker Notes"))
        assertTrue(text, text.contains("Ask Dana about the budget"))
    }

    @Test
    fun `a small epub whose chapter declares a DOCTYPE is still read`() {
        val chapter = """<?xml version="1.0" encoding="UTF-8"?>
            |<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
            |<html xmlns="http://www.w3.org/1999/xhtml"><head><title>One</title></head>
            |<body><h1>Chapter One</h1><p>Dana met Sam&nbsp;at noon.</p></body></html>""".trimMargin()
        val epub = zip(
            "Story.epub",
            "META-INF/container.xml" to CONTAINER.toByteArray(),
            "OEBPS/content.opf" to OPF_ONE_CHAPTER.toByteArray(),
            "OEBPS/chapter1.xhtml" to chapter.toByteArray(),
        )

        val text = EpubParser.parse(epub)

        assertTrue(text, text.contains("# Chapter One"))
        assertTrue(text, text.contains("Dana met Sam"))
    }

    private fun attach(file: File, mime: String): String =
        runBlocking { DocumentAsPromptTransformer.readDocumentFile(file, mime, file.name) }

    private fun readFile(file: File): JsonObject {
        val text = runBlocking {
            readFileTool().execute(Json.parseToJsonElement("""{"path":"${file.invariantSeparatorsPath}"}"""))
                .filterIsInstance<UIMessagePart.Text>().first().text
        }
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun refusalOf(block: () -> String): DocumentUnreadableException = try {
        block()
        throw AssertionError("the file was read instead of refused")
    } catch (e: DocumentUnreadableException) {
        e
    }

    private fun zip(name: String, vararg parts: Pair<String, ByteArray>): File {
        val file = tmp.newFile(name)
        ZipOutputStream(FileOutputStream(file)).use { out ->
            parts.forEach { (entry, bytes) ->
                out.putNextEntry(ZipEntry(entry))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }

    /** 15 MB of spaces packs into a few KB: under the 20 MB part cap, far past the 100x ratio. */
    private fun bombPart(open: String, close: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(open.toByteArray())
        val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
        repeat(15) { out.write(chunk) }
        out.write(close.toByteArray())
        return out.toByteArray()
    }

    private companion object {
        const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val P = "http://schemas.openxmlformats.org/presentationml/2006/main"
        const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
        const val CONTAINER =
            """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">""" +
                """<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>"""
        const val OPF_ONE_CHAPTER =
            """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="2.0">""" +
                """<manifest><item id="c1" href="chapter1.xhtml" media-type="application/xhtml+xml"/></manifest>""" +
                """<spine><itemref idref="c1"/></spine></package>"""
    }
}

package me.rerere.rikkahub.data.documents

import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipInputStream

/**
 * D6/D7 on a real WebView (the emulator only; never connectedAndroidTest): the engine prints a
 * PDF with no dialog and builds DOCX, PPTX and XLSX that are real files. The files stay in
 * Documents/Axon so they can be opened in the system viewer by hand.
 */
@RunWith(AndroidJUnit4::class)
class DocEngineDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val engine by lazy { DocEngine(context) }

    private val markdown = """
        # Hesabat: Bakı ofisi

        Qəhvə və çay — **qalın**, *kursiv*, `kod`. Привет, мир! Кириллица работает.

        | Ad | Məbləğ |
        |---|---:|
        | Kirayə | 1200 |
        | Yemək | 450 |

        Formula: ${'$'}E = mc^2${'$'}

        ${'$'}${'$'}
        \sum_{i=1}^{n} x_i^2 = \frac{a}{\sqrt{b}}
        ${'$'}${'$'}

        ```mermaid
        graph TD; A[Başla] --> B{Qərar}; B -->|Bəli| C[Son];
        ```
    """.trimIndent()

    private fun spec(kind: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("kind", kind)
        put("title", "Axon spike")
        put("images", buildJsonObject { })
        extra()
    }.toString()

    @Test
    fun pdfPrintsWithNoDialog(): Unit = runBlocking {
        val bytes = engine.render(DocFormat.PDF, spec("pdf") { put("markdown", markdown); put("theme", "clean") }, "Axon spike")
        assertEquals("%PDF-", bytes.copyOf(5).decodeToString())
        val saved = DocOutput.save(context, "Axon spike PDF", DocFormat.PDF, bytes)
        val copy = File(context.cacheDir, "spike.pdf").apply { writeBytes(bytes) }
        ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { pdf -> assertTrue("pages: ${pdf.pageCount}", pdf.pageCount >= 1) }
        }
        android.util.Log.i("DocEngineDeviceTest", "PDF ${bytes.size} bytes -> ${saved.path} ${saved.uri}")
    }

    @Test
    fun docxPptxXlsxAreRealFiles(): Unit = runBlocking {
        val docx = engine.render(DocFormat.DOCX, spec("docx") { put("markdown", markdown); put("theme", "classic") }, "Axon spike")
        val pptx = engine.render(
            DocFormat.PPTX,
            spec("pptx") {
                put("theme", "dark")
                put("slides", buildJsonArray {
                    add(buildJsonObject { put("title", "Axon təqdimatı"); put("layout", "title"); put("bullets", buildJsonArray { add(JsonPrimitive("Bakı, 2026")) }) })
                    add(buildJsonObject {
                        put("title", "Nəticələr")
                        put("bullets", buildJsonArray { add(JsonPrimitive("Birinci")); add(JsonPrimitive("Кириллица")) })
                        put("notes", "Qeydlər")
                    })
                })
            },
            "Axon spike",
        )
        val xlsx = engine.render(
            DocFormat.XLSX,
            spec("xlsx") {
                put("sheets", buildJsonArray {
                    add(buildJsonObject {
                        put("name", "Büdcə")
                        put("columns", buildJsonArray {
                            add(buildJsonObject { put("header", "Ad") })
                            add(buildJsonObject { put("header", "Məbləğ"); put("format", "currency") })
                        })
                        put("rows", buildJsonArray {
                            add(buildJsonArray { add(JsonPrimitive("Kirayə")); add(JsonPrimitive(1200)) })
                            add(buildJsonArray { add(JsonPrimitive("Cəm")); add(JsonPrimitive("=SUM(B2:B2)")) })
                        })
                    })
                })
            },
            "Axon spike",
        )
        assertTrue(zipEntries(docx).contains("word/document.xml"))
        assertTrue(zipEntries(pptx).contains("ppt/presentation.xml"))
        assertTrue(zipEntries(xlsx).contains("xl/workbook.xml"))
        DocOutput.save(context, "Axon spike", DocFormat.DOCX, docx)
        DocOutput.save(context, "Axon spike", DocFormat.PPTX, pptx)
        DocOutput.save(context, "Axon spike", DocFormat.XLSX, xlsx)
        val chart = engine.render(
            DocFormat.PNG,
            spec("chart_png") {
                put("chart", buildJsonObject {
                    put("type", "pie")
                    put("title", "Pay")
                    put("categories", buildJsonArray { add(JsonPrimitive("X")); add(JsonPrimitive("Y")) })
                    put("series", buildJsonArray { add(buildJsonObject { put("name", "s"); put("values", buildJsonArray { add(JsonPrimitive(3)); add(JsonPrimitive(2)) }) }) })
                })
            },
            "chart",
        )
        assertEquals(0x89.toByte(), chart[0])
        DocOutput.save(context, "Axon spike chart", DocFormat.PNG, chart)
    }

    @Test
    fun mathMlAndAChartPictureInPicturesAxon(): Unit = runBlocking {
        val math = engine.mathMl(listOf(MathSpan("E = mc^2", false), MathSpan("\\sum_{i=1}^n i", true), MathSpan("\\bad{", false)))
        assertTrue(math[0]!!.startsWith("<math"))
        assertTrue(math[1]!!.contains("display=\"block\""))
        assertEquals(null, math[2])
        val stacked = engine.render(
            DocFormat.PNG,
            spec("chart_png") {
                put("chart", buildJsonObject {
                    put("type", "stacked_bar")
                    put("title", "Xərclər")
                    put("categories", buildJsonArray { add(JsonPrimitive("Yan")); add(JsonPrimitive("Fev")) })
                    put("series", buildJsonArray {
                        add(buildJsonObject { put("name", "A"); put("values", buildJsonArray { add(JsonPrimitive(3)); add(JsonPrimitive(2)) }) })
                        add(buildJsonObject { put("name", "B"); put("values", buildJsonArray { add(JsonPrimitive(1)); add(JsonPrimitive(4)) }) })
                    })
                })
            },
            "chart",
        )
        val saved = DocOutput.save(context, "Axon spike stacked", DocFormat.PNG, stacked, DocOutput.PICTURES_DIR)
        assertTrue(saved.path, saved.path.contains("Pictures/Axon/Axon spike stacked") && saved.path.endsWith(".png"))
        android.util.Log.i("DocEngineDeviceTest", "chart -> ${saved.path} ${saved.uri}")
    }

    /**
     * T fix round 1, m11: the engine counts diagrams where it renders them, whatever the fence
     * form. 41 four-backtick chart fences handed to the engine directly (past make_document's
     * first-pass check) fail the job with too_many_diagrams, in a PDF and in Word.
     */
    @Test
    fun theEngineRefusesTheFortyFirstDiagramItself(): Unit = runBlocking {
        val fence = "````chart\n{\"type\":\"bar\",\"categories\":[\"a\"],\"series\":[{\"values\":[1]}]}\n````\n\n"
        for ((format, kind) in listOf(DocFormat.PDF to "pdf", DocFormat.DOCX to "docx")) {
            val code = try {
                engine.render(format, spec(kind) { put("markdown", fence.repeat(41)); put("theme", "clean") }, "Too many")
                null
            } catch (e: DocEngineException) {
                e.code
            }
            assertEquals(kind, "too_many_diagrams", code)
        }
    }

    /**
     * Fix round 1, I3: hostile HTML in the Markdown of a PDF (the model's, or a research report built
     * from web pages) never runs and leaves no script link. Each handler, if it ran, would rewrite
     * the page to HANDLER_RAN; a DOM change made before printing reaches the PDF, so the check does
     * not depend on whether the handler fires before or after the engine reports ready. The marker
     * is built from two halves, so the escaped tag text itself never contains it.
     * Page.getTextContents and getLinkContents are API 35.
     */
    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 35)
    fun hostileHtmlInAPdfNeverRuns(): Unit = runBlocking {
        val hostile = """
            # Report

            <img src=x onerror="document.getElementById('doc').textContent='HANDLER'+'_RAN'">
            <svg onload="document.getElementById('doc').textContent='HANDLER'+'_RAN'"></svg>
            <link rel=preconnect href="https://example.invalid">
            <a href="javascript:alert(1)">x</a> and [y](javascript:alert(2)) and [z](file:///data/data/x)

            A real link: [Axon](https://example.com/axon).
        """.trimIndent()
        val bytes = try {
            engine.render(DocFormat.PDF, spec("pdf") { put("markdown", hostile); put("theme", "clean") }, "Hostile")
        } catch (e: DocEngineException) {
            throw AssertionError("the PDF must be made, got ${e.code}: ${e.message}", e)
        }
        assertEquals("%PDF-", bytes.copyOf(5).decodeToString())
        val copy = File(context.cacheDir, "hostile.pdf").apply { writeBytes(bytes) }
        val (links, text) = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { pdf ->
                val pages = (0 until pdf.pageCount).map { i ->
                    pdf.openPage(i).use { page ->
                        page.linkContents.map { it.uri.toString() } to page.textContents.joinToString(" ") { it.text }
                    }
                }
                pages.flatMap { it.first } to pages.joinToString(" ") { it.second }
            }
        }
        android.util.Log.i("DocEngineDeviceTest", "hostile PDF links: $links")
        assertTrue("the page text is readable: $text", text.contains("Report"))
        assertTrue("no handler ran: $text", !text.contains("HANDLER_RAN"))
        assertTrue("the real link is kept (links are readable): $links", links.any { it.startsWith("https://example.com/axon") })
        assertTrue("no javascript: link: $links", links.none { it.startsWith("javascript:", ignoreCase = true) })
        assertTrue("no file: link: $links", links.none { it.startsWith("file:", ignoreCase = true) })
        assertTrue("no javascript: in the file", !bytes.decodeToString().contains("javascript:", ignoreCase = true))
    }

    private fun zipEntries(bytes: ByteArray): Set<String> {
        val names = HashSet<String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                names += entry.name
                entry = zip.nextEntry
            }
        }
        return names
    }
}

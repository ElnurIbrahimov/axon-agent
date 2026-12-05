package me.rerere.document

import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.PDFDocument
import java.io.File

// Each page allocates a native fitz Page and StructuredText that only finalize() releases;
// without an explicit destroy() call these pile up as native memory for as long as this pass
// runs. MAX_PAGES also bounds a pathological or malicious PDF: a page-by-page prompt dump has
// no use past a few hundred pages anyway, since no LLM context window holds that much text.
private const val MAX_PAGES = 300

/** Pages whose structured text is (near-)empty are scan candidates. */
private const val MIN_PAGE_TEXT_CHARS = 8

/** Result of a detailed parse: the same text [PdfParser.parserPdf] returns plus the pages
 *  that carry no usable text layer (scanned/image-only pages for the OCR fallback). */
data class PdfParseResult(
    val text: String,
    val pageCount: Int,
    val pagesRead: Int,
    /** 0-based indices of pages with (near-)no extractable text. */
    val emptyPageIndices: List<Int>,
)

object PdfParser {
    fun parserPdf(file: File): String = parsePdfDetailed(file).text

    /**
     * The original loop plus empty-page detection. The produced text is
     * byte-identical to the previous implementation for every page, so existing consumers
     * (web fetch/extract, page reader) behave exactly as before.
     */
    fun parsePdfDetailed(file: File): PdfParseResult {
        val document = PDFDocument.openDocument(file.absolutePath).asPDF()
        try {
            val pageCount = document.countPages()
            val pagesToRead = minOf(pageCount, MAX_PAGES)
            val result = StringBuilder()
            val emptyPages = ArrayList<Int>()
            for (i in 0 until pagesToRead) {
                val page = document.loadPage(i)
                try {
                    val structuredText = page.toStructuredText()
                    try {
                        val pageText = structuredText.asText()
                        if (isPageTextEmpty(pageText)) emptyPages += i
                        result.append("---")
                        result.append("Page ${i + 1}:\n")
                        result.append(pageText)
                        result.appendLine()
                    } finally {
                        structuredText.destroy()
                    }
                } finally {
                    page.destroy()
                }
            }
            if (pagesToRead < pageCount) {
                result.append("\n[Truncated: showing $pagesToRead of $pageCount pages]")
            }
            return PdfParseResult(
                text = result.toString(),
                pageCount = pageCount,
                pagesRead = pagesToRead,
                emptyPageIndices = emptyPages,
            )
        } finally {
            document.destroy()
        }
    }

    /**
     * Render one page to a PNG so the app's OCR fallback can read scanned
     * pages that have no text layer. Returns false when the page cannot be rendered.
     */
    fun renderPageToPng(
        file: File,
        pageIndex: Int,
        destination: File,
        maxDimension: Float = 1600f,
    ): Boolean = runCatching {
        val document = PDFDocument.openDocument(file.absolutePath).asPDF()
        try {
            val page = document.loadPage(pageIndex)
            try {
                val bounds = page.bounds
                val longest = maxOf(bounds.x1 - bounds.x0, bounds.y1 - bounds.y0).coerceAtLeast(1f)
                val scale = (maxDimension / longest).coerceIn(0.5f, 4f)
                // The vendored fitz bindings expose Rect as public fields and Matrix as a
                // plain [a,b,c,d,e,f] ctm; compose scale-then-shift directly (maps the
                // page's top-left to the origin) instead of chaining helpers.
                val ctm = Matrix(scale, 0f, 0f, scale, -bounds.x0 * scale, -bounds.y0 * scale)
                val pixmap = page.toPixmap(ctm, ColorSpace.DeviceRGB, false)
                try {
                    pixmap.saveAsPNG(destination.absolutePath)
                } finally {
                    pixmap.destroy()
                }
            } finally {
                page.destroy()
            }
        } finally {
            document.destroy()
        }
        destination.exists() && destination.length() > 0
    }.getOrDefault(false)

    /** Pure page-emptiness rule, kept outside the fitz loop so it is unit-testable without
     *  the native library. */
    internal fun isPageTextEmpty(pageText: String): Boolean =
        pageText.count { !it.isWhitespace() } < MIN_PAGE_TEXT_CHARS
}

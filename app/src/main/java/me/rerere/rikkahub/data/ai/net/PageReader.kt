package me.rerere.rikkahub.data.ai.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.document.PdfParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Shared reader helpers for the web tools and the research engine: PDF sniffing, a bounded
 * stream read that continues after a sniff prefix, and mupdf-backed PDF text extraction.
 *
 * Before this, a PDF URL hit the HTML extractor and produced `empty_extraction` (or mojibake
 * through the UTF-8 decode) even though the app already ships a working mupdf parser for
 * uploaded documents — the same gap the plan's S1 item closes.
 */
object PageReader {

    /** Hard cap for PDF bytes read from the network (~6 MB; text PDFs are far smaller). */
    const val PDF_BYTE_CAP = 6 * 1024 * 1024

    /** Bytes examined when deciding whether a body is a PDF. */
    private const val SNIFF_BYTES = 1024

    /** True when the content type says PDF or the first bytes carry the %PDF- magic. */
    fun isPdf(contentType: String?, head: ByteArray): Boolean {
        if (contentType?.contains("application/pdf", ignoreCase = true) == true) return true
        if (head.size < 5) return false
        return head[0] == '%'.code.toByte() &&
            head[1] == 'P'.code.toByte() &&
            head[2] == 'D'.code.toByte() &&
            head[3] == 'F'.code.toByte() &&
            head[4] == '-'.code.toByte()
    }

    /**
     * Read a small prefix from the start of [ins] so the caller can sniff the body type
     * before committing to a byte cap.
     */
    fun sniff(ins: InputStream, sniffBytes: Int = SNIFF_BYTES): ByteArray =
        readBoundedWithHead(ins, ByteArray(0), sniffBytes).first

    /**
     * Continue reading after an already-consumed [head], up to [cap] total bytes (head
     * included), plus one probe byte to detect overflow. Mirrors the tools' readBounded
     * contract — cap+1 bytes buffered at most, truncation flagged past the cap — so the
     * existing envelope semantics keep meaning the same thing.
     */
    fun readBoundedWithHead(ins: InputStream, head: ByteArray, cap: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream(minOf(cap, 8 * 1024) + head.size)
        out.write(head)
        val buf = ByteArray(8192)
        val limit = cap.toLong() + 1
        var total = head.size.toLong()
        while (total < limit) {
            val want = minOf(buf.size.toLong(), limit - total).toInt()
            val read = ins.read(buf, 0, want)
            if (read < 0) break
            out.write(buf, 0, read)
            total += read
        }
        val bytes = out.toByteArray()
        return bytes to (bytes.size > cap)
    }

    /**
     * Extract text from PDF [bytes] via the vendored mupdf parser (the same parser document
     * uploads use). Writes a temp file under [tempDir] because the parser is file-based.
     * Returns null when [tempDir] is null, the bytes cannot be parsed, or the document has
     * no text layer (scanned pages) — the caller surfaces that as an explicit error rather
     * than an empty success.
     *
     * [parser] is injectable so JVM unit tests can pin the flow without the native library.
     */
    suspend fun pdfText(
        tempDir: File?,
        bytes: ByteArray,
        parser: (File) -> String? = { PdfParser.parserPdf(it) },
    ): String? = withContext(Dispatchers.IO) {
        val dir = tempDir ?: return@withContext null
        val file = runCatching {
            File.createTempFile("page-reader-", ".pdf", dir)
        }.getOrNull() ?: return@withContext null
        try {
            file.writeBytes(bytes)
            val text = runCatching { parser(file) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            text?.takeIf { it.isNotBlank() }
        } finally {
            runCatching { file.delete() }
        }
    }
}

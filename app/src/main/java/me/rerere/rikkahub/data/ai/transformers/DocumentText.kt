package me.rerere.rikkahub.data.ai.transformers

import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.document.XlsxParser
import java.io.File

/** The document formats Axon reads as text, and the old binary Office ones it explains instead. */
enum class DocumentKind(val mime: String, val extension: String) {
    PDF("application/pdf", "pdf"),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
    PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx"),
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
    EPUB("application/epub+zip", "epub"),

    /** .doc, .xls, .ppt: binary formats no parser here reads. */
    LEGACY_OFFICE("application/octet-stream", ""),
}

private val LEGACY_MIMES = setOf("application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint")
private val LEGACY_EXTENSIONS = mapOf("doc" to "docx", "xls" to "xlsx", "ppt" to "pptx")

/**
 * Which parser reads a file: by its MIME type first, else by its extension (a Telegram download
 * or a file on the phone often has only a name). Null for anything else (read as plain text).
 */
fun documentKindOf(mime: String?, fileName: String?): DocumentKind? {
    val normalized = mime?.substringBefore(';')?.trim()?.lowercase()
    DocumentKind.entries.firstOrNull { it != DocumentKind.LEGACY_OFFICE && it.mime == normalized }?.let { return it }
    if (normalized in LEGACY_MIMES) return DocumentKind.LEGACY_OFFICE
    val extension = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
    if (extension.isEmpty()) return null
    if (extension in LEGACY_EXTENSIONS) return DocumentKind.LEGACY_OFFICE
    return DocumentKind.entries.firstOrNull { it.extension == extension }
}

/** What the model reads for an old binary Office file instead of its raw bytes. */
fun legacyOfficeMessage(fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val modern = LEGACY_EXTENSIONS[extension]
    val target = if (modern != null) ".$modern" else ".docx, .xlsx or .pptx"
    return "[$fileName is an old Office format${if (modern != null) " (.$extension)" else ""} that Axon cannot read. " +
        "Open it in Word, Excel or PowerPoint (or Google Docs, Sheets or Slides), save it as $target, and send that file instead.]"
}

/** The parsers behind every document Axon reads: chat attachments, Telegram files and read_file. */
object DocumentText {
    /** MuPDF is native code; JVM tests put a stand-in here. */
    @Volatile
    internal var pdfText: (File) -> String = { PdfParser.parserPdf(it) }

    /** [file] as text through its kind's parser (a PDF without the OCR pass). */
    fun parse(file: File, kind: DocumentKind, fileName: String): String = when (kind) {
        DocumentKind.PDF -> pdfText(file)
        DocumentKind.DOCX -> DocxParser.parse(file)
        DocumentKind.PPTX -> PptxParser.parse(file)
        DocumentKind.XLSX -> XlsxParser.parse(file)
        DocumentKind.EPUB -> EpubParser.parse(file)
        DocumentKind.LEGACY_OFFICE -> legacyOfficeMessage(fileName)
    }
}

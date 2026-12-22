package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.PdfParser
import java.io.File

object DocumentAsPromptTransformer : InputMessageTransformer {
    /** Scanned pages OCR'd per document; beyond this the marker says so. */
    private const val MAX_OCR_PAGES = 10

    /** The note a PDF gets when no page could be OCR'd; such a reading is not cached. */
    private const val OCR_NOT_RUN_MARKER = "OCR produced nothing"

    /** The note for pages the OCR model failed on; such a reading is not cached either. */
    private const val OCR_PAGE_FAILED_MARKER = "page(s) could not be read by OCR"

    /** A plain-text attachment is read up to this many bytes. */
    private const val MAX_PLAIN_READ_BYTES = 2 * 1024 * 1024

    /**
     * The mark on a document from a chat he is not present for (a Telegram group, another person's
     * chat): its PDF is read from the text layer only, never through the OCR model.
     */
    val NO_OCR_METADATA: kotlinx.serialization.json.JsonObject =
        kotlinx.serialization.json.buildJsonObject { put("ocr", kotlinx.serialization.json.JsonPrimitive(false)) }

    /** Whether [document]'s scanned pages may go through the OCR model. */
    fun ocrAllowed(document: UIMessagePart.Document): Boolean =
        (document.metadata?.get("ocr") as? kotlinx.serialization.json.JsonPrimitive)?.content != "false"

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        if (documents.isNotEmpty()) {
                            documents.forEach { document ->
                                val content = readDocumentContentCached(document, ctx.context.cacheDir)
                                val path = resolveWorkspacePath(document.url)
                                add(0, UIMessagePart.Text(uploadFileBlock(document.fileName, path, content)))
                            }
                        }
                        val images = filterIsInstance<UIMessagePart.Image>()
                        images.forEach { image ->
                            val path = resolveWorkspacePath(image.url) ?: return@forEach
                            add(0, UIMessagePart.Text(uploadFileBlock(File(path).name, path, content = null)))
                        }
                    }
                )
            }
        }
    }

    /** A PDF's text layer only (a document from a chat he is not present for): no OCR model calls. */
    private fun parsePdfTextLayer(file: File): String {
        val parsed = PdfParser.parsePdfDetailed(file)
        if (parsed.emptyPageIndices.isEmpty()) return parsed.text
        return parsed.text + "\n[Note: ${parsed.emptyPageIndices.size} of ${parsed.pagesRead} page(s) had no readable " +
            "text layer; they are not OCR'd for a document from a chat the owner is not in]\n"
    }

    /**
     * scanned/image-only PDFs used to yield silently "empty" text. Pages
     * whose structured text is empty are rendered (fitz) and run through the SAME OCR
     * model path chat images already use; the appended note tells the model (and the
     * transcript) exactly what happened, including when OCR is not configured.
     */
    private suspend fun parsePdfWithOcrFallback(file: File): String {
        val parsed = PdfParser.parsePdfDetailed(file)
        if (parsed.emptyPageIndices.isEmpty()) return parsed.text
        val sb = StringBuilder(parsed.text)
        val toOcr = parsed.emptyPageIndices.take(MAX_OCR_PAGES)
        var ocrPages = 0
        var ocrFailedPages = 0
        for (pageIndex in toOcr) {
            val png = runCatching {
                File.createTempFile("pdf-page-", ".png").apply { deleteOnExit() }
            }.getOrNull() ?: break
            val rendered = PdfParser.renderPageToPng(file, pageIndex, png)
            if (rendered) {
                val ocrText = OcrTransformer.performOcr(
                    UIMessagePart.Image(url = png.toUri().toString())
                )
                sb.append("\n---Page ${pageIndex + 1} (OCR):\n").append(ocrText).append('\n')
                // performOcr answers "[Image...]" (no OCR model, or a timeout) or "[ERROR..."
                // instead of throwing: that page was not read.
                if (ocrText.startsWith("[Image") || ocrText.startsWith("[ERROR")) ocrFailedPages++ else ocrPages++
            }
            png.delete()
        }
        sb.append("\n[Note: ${parsed.emptyPageIndices.size} of ${parsed.pagesRead} page(s) had no readable text layer")
        if (ocrPages > 0) {
            sb.append("; $ocrPages were OCR'd (see the ---Page N (OCR) sections)")
        } else {
            sb.append("; $OCR_NOT_RUN_MARKER (is an OCR model configured in Settings?)")
        }
        if (ocrFailedPages > 0) {
            sb.append("; $ocrFailedPages $OCR_PAGE_FAILED_MARKER")
        }
        if (parsed.emptyPageIndices.size > toOcr.size) {
            sb.append("; OCR capped at $MAX_OCR_PAGES pages")
        }
        sb.append("]\n")
        return sb.toString()
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(url: String): String? {
        val file = runCatching { url.toUri().toFile() }.getOrNull() ?: return null
        return resolveWorkspacePathForFile(file)
    }

    // 纯函数, 不依赖 android.net.Uri, 以便单元测试覆盖 upload 目录网关判断
    internal fun resolveWorkspacePathForFile(file: File): String? {
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    /**
     * The document's text, read once per file version. Every step of every turn re-ran this
     * for every document in the history - a scanned PDF's pages went through the OCR model
     * again on each step (up to 10 vision calls a time), and the OCR text varying between runs
     * broke the provider's prompt cache too. Keyed by path, size, modified time and type; an
     * error, or a PDF whose OCR could not run, is not kept, so it is tried again.
     */
    private suspend fun readDocumentContentCached(document: UIMessagePart.Document, cacheDir: File): String {
        val file = runCatching { document.url.toUri().toFile() }
            .onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }
            .getOrNull()
            ?.takeIf { it.isFile }
            ?: return readDocumentContent(document)
        val key = documentCacheKey(file.absolutePath, file.length(), file.lastModified(), document.mime)
        val cached = File(cacheDir, "doc_text/$key.txt")
        if (cached.isFile) {
            runCatching { return cached.readBytes().decodeToString() }
                .onFailure { android.util.Log.w("DocumentAsPrompt", "cached text unreadable; reading again", it) }
        }
        val text = capDocumentText(readDocumentContent(document))
        if (!text.startsWith("[ERROR") && !text.contains(OCR_NOT_RUN_MARKER) && !text.contains(OCR_PAGE_FAILED_MARKER)) {
            runCatching {
                cached.parentFile?.mkdirs()
                // A temp file of its own: two turns reading the same attachment at once
                // must not write into one file.
                val temp = File.createTempFile(key, ".tmp", cached.parentFile)
                temp.writeBytes(text.encodeToByteArray())
                if (!temp.renameTo(cached)) temp.delete()
            }.onFailure { android.util.Log.w("DocumentAsPrompt", "could not cache document text", it) }
        }
        return text
    }

    private suspend fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        // A document part can name any path; credential stores stay unreadable, as for the file tools.
        if (me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard.check(file.path) != null) {
            return "[ERROR, file not allowed: ${document.fileName}]"
        }
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return readDocumentFile(file, document.mime, document.fileName, ocrAllowed(document))
    }

    /**
     * [file]'s text for the model (an attachment whose checks already passed), by its MIME type or
     * else its name: PDF (with the OCR pass unless [allowOcr] is false), DOCX, PPTX, XLSX and EPUB
     * through their parsers; an old .doc/.xls/.ppt gets a "save it as …" message, never its raw bytes.
     * A damaged or refused file (the parsers throw) becomes an "[ERROR" note, which is never cached;
     * a refusal (too large, a zip bomb, a DOCTYPE) says why.
     */
    internal suspend fun readDocumentFile(file: File, mime: String, fileName: String, allowOcr: Boolean = true): String {
        return runCatching {
            when (val kind = documentKindOf(mime, fileName)) {
                DocumentKind.PDF -> if (allowOcr) parsePdfWithOcrFallback(file) else parsePdfTextLayer(file)
                null -> {
                    // Bounded: a 50 MB log used to be read whole into memory on every step.
                    if (file.length() <= MAX_PLAIN_READ_BYTES) file.readText() else readHead(file, MAX_PLAIN_READ_BYTES)
                }
                else -> DocumentText.parse(file, kind, fileName)
            }
        }.getOrElse { e ->
            android.util.Log.w("DocumentAsPrompt", "document could not be read", e)
            val reason = (e as? me.rerere.document.DocumentUnreadableException)?.message
            if (reason != null) "[ERROR, failed to read file: $fileName; $reason]" else "[ERROR, failed to read file: $fileName]"
        }
    }
}

/**
 * The block the model reads for an attached file; without [content] (an image) only its name and path.
 * Joined, never margin-trimmed: a table row starts with the "|" that trimMargin takes off.
 */
internal fun uploadFileBlock(fileName: String, path: String?, content: String?): String = buildString {
    append("<UploadFile name=\"").append(fileName).append('"')
    path?.let { append(" path=\"").append(it).append('"') }
    if (content == null) append(" />") else append(">\n```\n").append(content).append("\n```\n</UploadFile>")
}

/** Longest document text sent to the model; the rest stays in the file for the workspace tools. */
internal const val MAX_DOCUMENT_TEXT_CHARS = 200_000

/** [text] cut at [MAX_DOCUMENT_TEXT_CHARS] with a note saying how much was left out. */
internal fun capDocumentText(text: String): String =
    if (text.length <= MAX_DOCUMENT_TEXT_CHARS) {
        text
    } else {
        text.take(MAX_DOCUMENT_TEXT_CHARS) +
            "\n[truncated: ${text.length - MAX_DOCUMENT_TEXT_CHARS} more characters; read the file with a workspace tool for the rest]"
    }

/** The first [limit] bytes of [file] as text (API 26 has no readNBytes). */
internal fun readHead(file: File, limit: Int): String {
    val buffer = ByteArray(limit)
    var read = 0
    file.inputStream().use { input ->
        while (read < limit) {
            val n = input.read(buffer, read, limit - read)
            if (n < 0) break
            read += n
        }
    }
    return buffer.copyOf(read).decodeToString() + "\n[truncated: the file is larger than ${limit / 1024 / 1024} MB]"
}

/** A stable file-version key for the document text cache. */
internal fun documentCacheKey(path: String, size: Long, modifiedMs: Long, mime: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        // "v2": older builds cached a damaged file's error text as if it were its content.
        .digest("v2|$path|$size|$modifiedMs|$mime".toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

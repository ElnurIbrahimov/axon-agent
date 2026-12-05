package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.transformers.DocumentKind
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D3: a document he sends the bot is read like a composer attachment: a Document part next to
 * the attachment note, kept in the chat's own files (the Telegram inbox empties after a day).
 */
class TelegramDocumentPartsTest {

    private fun download(name: String?, mime: String?, kind: AttachmentKind = AttachmentKind.DOCUMENT, saved: String? = "/sdcard/Download/telegram_inbox/7/$name") =
        DownloadedAttachment(
            attachment = TelegramAttachment(
                fileId = "id-$name",
                kind = kind,
                originalFileName = name,
                mimeType = mime,
                sizeBytes = 1000,
                durationSec = null,
            ),
            savedPath = saved,
            skipReason = if (saved == null) "exceeds 20 MB cap" else null,
        )

    @Test
    fun ocrIsSkippedForDocumentsFromChatsHeIsNotPresentFor() {
        // Fix round 1, m8: a scanned PDF from a group or another person's chat used to cost up to 10
        // OCR model calls he never asked for; its text layer is still read.
        val fromGroup = documentPartsFor(listOf(download("scan.pdf", "application/pdf")), ocr = false) { null }.single()
        val fromHim = documentPartsFor(listOf(download("scan.pdf", "application/pdf")), ocr = true) { null }.single()

        assertEquals(false, me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer.ocrAllowed(fromGroup))
        assertEquals(true, me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer.ocrAllowed(fromHim))
        // A composer attachment (no mark) keeps OCR.
        val composer = me.rerere.ai.ui.UIMessagePart.Document(url = "file:///x.pdf", fileName = "x.pdf", mime = "application/pdf")
        assertEquals(true, me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer.ocrAllowed(composer))
    }

    @Test
    fun telegramDocxBecomesDocumentPart() {
        val kept = mutableListOf<File>()
        val parts = documentPartsFor(
            listOf(download("Plan.docx", DocumentKind.DOCX.mime)),
        ) { file -> kept += file; "file:///data/user/0/app/files/upload/uuid-Plan.docx" }

        assertEquals(1, parts.size)
        val part = parts.single()
        assertEquals("file:///data/user/0/app/files/upload/uuid-Plan.docx", part.url)
        assertEquals("Plan.docx", part.fileName)
        assertEquals(DocumentKind.DOCX.mime, part.mime)
        assertEquals("/sdcard/Download/telegram_inbox/7/Plan.docx", kept.single().invariantSeparatorsPath)
    }

    @Test
    fun `pdf, xlsx and an old xls by name become parts, voice, zip and skipped files do not`() {
        val parts = documentPartsFor(
            listOf(
                download("scan.pdf", "application/pdf"),
                download("Budget.xlsx", "application/octet-stream"),
                download("old.xls", "application/vnd.ms-excel"),
                download("archive.zip", "application/zip"),
                download(null, "audio/ogg", kind = AttachmentKind.VOICE, saved = "/sdcard/Download/telegram_inbox/7/v.ogg"),
                download("huge.pdf", "application/pdf", saved = null),
            ),
        ) { file -> "file://${file.invariantSeparatorsPath}" }

        assertEquals(listOf("scan.pdf", "Budget.xlsx", "old.xls"), parts.map { it.fileName })
        assertEquals(DocumentKind.XLSX.mime, parts[1].mime)
        assertEquals("application/vnd.ms-excel", parts[2].mime)
    }

    @Test
    fun `a copy that fails still reads the inbox file`() {
        val parts = documentPartsFor(listOf(download("a.pdf", "application/pdf"))) { null }

        assertTrue(parts.single().url, parts.single().url.endsWith("/sdcard/Download/telegram_inbox/7/a.pdf"))
        assertTrue(parts.single().url.startsWith("file://"))
    }

    @Test
    fun someoneElsesDocumentStaysInTheCacheNotHisAttachments() {
        // Z1-A minor: a document from another person's chat or a group is not copied into filesDir/upload.
        val cache = "/data/user/0/app/cache/telegram_inbox/42/inv.pdf"
        val theirs = documentPartsFor(
            listOf(download("inv.pdf", "application/pdf", saved = cache)),
            keep = documentKeep(fromOwner = false) { error("someone else's document must not reach his attachments") },
        ).single()
        assertEquals("file://$cache", theirs.url)
        val his = documentPartsFor(
            listOf(download("inv.pdf", "application/pdf")),
            keep = documentKeep(fromOwner = true) { "file:///data/user/0/app/files/upload/uuid-inv.pdf" },
        ).single()
        assertEquals("file:///data/user/0/app/files/upload/uuid-inv.pdf", his.url)
    }
}

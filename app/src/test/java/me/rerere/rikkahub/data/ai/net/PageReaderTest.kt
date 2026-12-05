package me.rerere.rikkahub.data.ai.net

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageReaderTest {

    @Test
    fun `isPdf detects the content type case-insensitively`() {
        assertTrue(PageReader.isPdf("application/pdf", ByteArray(0)))
        assertTrue(PageReader.isPdf("Application/PDF; charset=binary", ByteArray(0)))
        assertFalse(PageReader.isPdf("text/html", "<html>".toByteArray()))
        // A mislabeled body is still rescued by the magic bytes.
        assertTrue(PageReader.isPdf("application/octet-stream", "%PDF-1.7".toByteArray()))
    }

    @Test
    fun `isPdf detects the magic bytes without a content type`() {
        assertTrue(PageReader.isPdf(null, "%PDF-1.7\n...".toByteArray()))
        assertFalse(PageReader.isPdf(null, "<html><body>".toByteArray()))
        assertFalse(PageReader.isPdf(null, ByteArray(0)))
        assertFalse(PageReader.isPdf(null, "%PD".toByteArray()))
    }

    @Test
    fun `readBoundedWithHead continues after the head and flags overflow past cap plus one`() {
        val head = "1234".toByteArray()

        val (short, shortTruncated) = PageReader.readBoundedWithHead("567".byteInputStream(), head, cap = 8)
        assertEquals("1234567", String(short))
        assertFalse(shortTruncated)

        val (over, overTruncated) = PageReader.readBoundedWithHead("56789".byteInputStream(), head, cap = 8)
        assertEquals(9, over.size)
        assertEquals("123456789", String(over))
        assertTrue(overTruncated)
    }

    @Test
    fun `readBoundedWithHead counts the head against the cap`() {
        val head = ByteArray(100) { 1 }
        val (bytes, truncated) = PageReader.readBoundedWithHead(ByteArray(100).inputStream(), head, cap = 150)
        assertEquals(151, bytes.size)
        assertTrue(truncated)
    }

    @Test
    fun `sniff reads only a small prefix`() {
        val big = ByteArray(10_000) { 'a'.code.toByte() }
        val head = PageReader.sniff(big.inputStream())
        assertEquals(1025, head.size) // sniff cap + probe byte
    }

    @Test
    fun `pdfText returns null without a temp dir`() = runBlocking {
        assertNull(PageReader.pdfText(null, "%PDF-1.4".toByteArray(), parser = { "TEXT" }))
    }

    @Test
    fun `pdfText parses through the injected parser and cleans the temp file up`() = runBlocking {
        val dir = Files.createTempDirectory("page-reader-test").toFile()
        try {
            var seenBytes = -1
            val text = PageReader.pdfText(dir, "%PDF-1.4 body".toByteArray()) { file ->
                assertTrue(file.exists())
                seenBytes = file.readBytes().size
                "PARSED TEXT"
            }
            assertEquals("PARSED TEXT", text)
            assertEquals("%PDF-1.4 body".length, seenBytes)
            // The temp file must not survive the call.
            assertEquals(0, dir.listFiles()?.size ?: -1)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pdfText returns null when the parser throws or yields blank text`() = runBlocking {
        val dir = Files.createTempDirectory("page-reader-test").toFile()
        try {
            assertNull(PageReader.pdfText(dir, "%PDF-1.4".toByteArray()) { throw IllegalStateException("bad pdf") })
            assertNull(PageReader.pdfText(dir, "%PDF-1.4".toByteArray()) { "   \n" })
            assertEquals(0, dir.listFiles()?.size ?: -1)
        } finally {
            dir.deleteRecursively()
        }
    }
}

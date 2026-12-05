package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.search.net.decodeBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.Charset

class WebFetchDecodeTest {

    @Test
    fun `honours an explicit charset in content type`() {
        val text = "Grüße"
        val bytes = text.toByteArray(Charset.forName("ISO-8859-1"))

        val out = decodeBody(bytes, bytes.size, "text/html; charset=ISO-8859-1")

        assertEquals(text, out)
    }

    @Test
    fun `strips quotes around the charset token`() {
        val text = "Grüße"
        val bytes = text.toByteArray(Charset.forName("ISO-8859-1"))

        val out = decodeBody(bytes, bytes.size, "text/html; charset=\"ISO-8859-1\"")

        assertEquals(text, out)
    }

    @Test
    fun `defaults to utf8 when the header omits a charset`() {
        val text = "héllo"
        val bytes = text.toByteArray(Charsets.UTF_8)

        assertEquals(text, decodeBody(bytes, bytes.size, "text/html"))
        assertEquals(text, decodeBody(bytes, bytes.size, null))
    }

    @Test
    fun `falls back to utf8 on an unknown charset name rather than throwing`() {
        val text = "hello"
        val bytes = text.toByteArray(Charsets.UTF_8)

        assertEquals(text, decodeBody(bytes, bytes.size, "text/html; charset=not-a-real-charset"))
    }

    @Test
    fun `decodes only the first len bytes`() {
        val bytes = "abcdef".toByteArray(Charsets.UTF_8)

        assertEquals("abc", decodeBody(bytes, 3, "text/plain"))
    }

    @Test
    fun `a page that names its charset only in a meta tag reads correctly`() {
        // R6.7: without a charset in the header, GBK and windows-1251 pages came out garbled.
        val gbk = "<html><head><meta charset=\"gbk\"></head><body>电池价格下降</body></html>".toByteArray(Charset.forName("GBK"))
        assertEquals(true, decodeBody(gbk, gbk.size, "text/html").contains("电池价格下降"))
        val ru = "<meta http-equiv=\"Content-Type\" content=\"text/html; charset=windows-1251\"><p>Цена батареи</p>"
            .toByteArray(Charset.forName("windows-1251"))
        assertEquals(true, decodeBody(ru, ru.size, "text/html").contains("Цена батареи"))
    }
}

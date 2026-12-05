package me.rerere.document

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M15 - the pure page-emptiness rule behind the scanned-PDF OCR fallback. */
class PdfParserEmptinessTest {

    @Test
    fun `whitespace-only and near-empty pages count as empty`() {
        assertTrue(PdfParser.isPageTextEmpty(""))
        assertTrue(PdfParser.isPageTextEmpty("   \n \t  "))
        assertTrue(PdfParser.isPageTextEmpty("1"))
        assertTrue(PdfParser.isPageTextEmpty(" iv "))
    }

    @Test
    fun `pages with real content are not empty`() {
        assertFalse(PdfParser.isPageTextEmpty("This page has a text layer."))
        assertFalse(PdfParser.isPageTextEmpty("Invoice 2026"))
    }
}

package me.rerere.rikkahub.data.email

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Group E fix round 1, m3: a link always shows where it really goes, in ASCII, so a lookalike
 * (a Cyrillic "а" in paypal) reads as its punycode domain, not as its label; table cells stay apart.
 */
class EmailHtmlTest {

    @Test
    fun lookalikeLinkShowsItsPunycodeDomain() {
        val text = EmailHtml.toText("""<p><a href="https://pаypal.com/verify">Verify your PayPal account</a></p>""")
        assertTrue(text, text.startsWith("Verify your PayPal account (xn--"))
        assertFalse("never the label alone", text == "Verify your PayPal account")
        assertEquals("xn--pypal-4ve.com", EmailHtml.linkDomain("https://pаypal.com/verify"))
    }

    @Test
    fun underscoreAndOddHostsStillShowADomain() {
        assertEquals("my_host.example", EmailHtml.linkDomain("https://my_host.example/a"))
        assertEquals("shop.example.com", EmailHtml.linkDomain("https://user:pw@www.shop.example.com:8443/x?y=1"))
        assertEquals("email", EmailHtml.linkDomain("mailto:a@b.c"))
        val unknown = EmailHtml.toText("""<a href="javascript:void(0)">Click</a>""")
        assertEquals("a link with no host says so", "Click (link)", unknown)
    }

    @Test
    fun tableCellsAreSeparated() {
        val text = EmailHtml.toText(
            "<table><tr><th>Item</th><th>Price</th></tr><tr><td>Total</td><td>$123.45</td></tr></table>",
        )
        assertTrue(text, "Item | Price" in text)
        assertTrue(text, "Total | $123.45" in text)
        assertFalse(text, "Total$123.45" in text)
    }
}

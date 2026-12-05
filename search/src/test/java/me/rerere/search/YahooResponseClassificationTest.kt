package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Research upgrade R2.2 - Yahoo mobile results. The fixture is a trimmed excerpt of a live capture
 * from 2026-11-02 (`search.yahoo.com/mobile/s?p=lemon+squeezy+payout+fees`): result blocks are
 * `section.algo-sr`, the title is the link's aria-label, the destination sits in `/RU=`.
 */
class YahooResponseClassificationTest {

    private val resultsHtml = """
        <html><body><section id="main-algo"><section id="algo-bd">
          <section class="dd fst algo s-algo algo-sr Sr"><div class="grp grp-talgo ag-1"><div class="compTitle p-r">
            <h3 class="title d-ib mt-42"><a class="s-title fz-m" referrerpolicy="origin"
              href="https://r.search.yahoo.com/_ylt=A2RSuR4Zs.hq_wIATnFx.9w4;_ylu=Y29sbw/RV=2/RE=1794844698/RO=10/RU=https%3a%2f%2fdocs.lemonsqueezy.com%2fhelp%2fgetting-started%2ffees/RK=2/RS=R.InoMprB-"
              aria-label="Docs: Fees &bull; Lemon Squeezy"><span class="title-url"><span>Lemon Squeezy</span>https://docs.lemonsqueezy.com</span>Docs: Fees &bull; Lemon Squeezy</a></h3></div>
            <div class="compText aAbs"><p>A flat fee of $0.50 per payout for accounts in the US.</p></div></div></section>
          <section class="dd algo s-algo algo-sr Sr"><div class="compTitle"><h3 class="title"><a class="s-title"
              href="https://r.search.yahoo.com/_ylt=Ab;_ylu=Y2/RV=2/RE=1/RO=10/RU=https%3a%2f%2ffeeflowcalculator.com%2flemon-squeezy-fee-calculator/RK=2/RS=abc-"><span class="title-url">feeflowcalculator.com</span>Lemon Squeezy Fee Calculator 2026</a></h3></div>
            <div class="compText"><p>Lemon Squeezy charges 5.0% + $0.50 per transaction.</p></div></section>
          <section class="dd algo s-algo algo-sr Sr"><div class="compTitle"><h3 class="title"><a class="s-title"
              href="https://r.search.yahoo.com/_ylt=Ac/RV=2/RU=https%3a%2f%2fdocs.lemonsqueezy.com%2fhelp%2fgetting-started%2ffees/RK=2/RS=x-">Duplicate of the first</a></h3></div></section>
        </section></section></body></html>
    """.trimIndent()

    @Test
    fun `result blocks become items with their real destination`() {
        val outcome = classifyYahooResponse(200, resultsHtml, limit = 10)
        assertTrue(outcome is YahooOutcome.Results)
        val items = (outcome as YahooOutcome.Results).items
        assertEquals(2, items.size)
        assertEquals("https://docs.lemonsqueezy.com/help/getting-started/fees", items[0].url)
        assertEquals("Docs: Fees • Lemon Squeezy", items[0].title)
        assertEquals("A flat fee of $0.50 per payout for accounts in the US.", items[0].text)
        assertEquals("Lemon Squeezy Fee Calculator 2026", items[1].title)
    }

    @Test
    fun `the limit is respected`() {
        val items = (classifyYahooResponse(200, resultsHtml, limit = 1) as YahooOutcome.Results).items
        assertEquals(1, items.size)
    }

    @Test
    fun `a page without result blocks is a block, never an empty answer`() {
        assertTrue(classifyYahooResponse(200, "<html><body><p>Please verify</p></body></html>", 10) is YahooOutcome.Blocked)
        assertTrue(classifyYahooResponse(429, "", 10) is YahooOutcome.Blocked)
    }

    @Test
    fun `redirect links decode and Yahoo's own pages are not results`() {
        assertEquals("https://a.example/x?y=1", yahooTarget("https://r.search.yahoo.com/_ylt=1/RU=https%3a%2f%2fa.example%2fx%3fy%3d1/RK=2/RS=z"))
        assertEquals("https://direct.example/", yahooTarget("https://direct.example/"))
        assertNull(yahooTarget("https://search.yahoo.com/mobile/s?p=more"))
        assertNull(yahooTarget("javascript:void(0)"))
    }

    @Test
    fun `yahoo's own cooldown is a gate refusal, not a failure`() {
        // The chain books a breaker refusal as "not tried"; any other rate-limit error grows the cooldown.
        val refusal = yahooRateLimited(5_000)
        assertTrue("refusal is $refusal", refusal is SearchBreakerOpenException)
        assertTrue(refusal.message!!.contains("about 5s"))
    }

    @Test
    fun `the query is url-encoded into the mobile endpoint`() {
        assertEquals("https://search.yahoo.com/mobile/s?p=lemon+squeezy+%26+fees", buildYahooUrl("lemon squeezy & fees"))
    }
}

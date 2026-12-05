package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search round (Phase B) pins: Bing SERP classification into Results / genuine Empty /
 * Blocked, the click-tracker URL resolution, and the rule that the "There are no results"
 * phrase inside scripts never marks a result page as empty.
 *
 * Fixtures are trimmed excerpts of live captures taken on 2026-09-30: the `b_algo` block from
 * `q=github`, the `b_no` container from a gibberish query, and the `ck/a`-wrapped link with its
 * `u=` base64url destination parameter.
 */
class BingResponseClassificationTest {

    private val resultsHtml = """
        <html><body>
          <ol id="b_results">
            <li class="b_algo" data-id iid=SERP.5323>
              <div class="b_tpcn"><a class="tilk" href="https://www.bing.com/ck/a?!&amp;&amp;p=68340ca0ec5bd207&amp;u=a1aHR0cHM6Ly9naXRodWIuY29tLw&amp;ntb=1"><cite>https://github.com</cite></a></div>
              <h2 class=""><a target="_blank" href="https://www.bing.com/ck/a?!&amp;&amp;p=68340ca0ec5bd207&amp;u=a1aHR0cHM6Ly9naXRodWIuY29tLw&amp;ntb=1" h="ID=SERP,5121.2"><strong>GitHub</strong> &#183; Change is constant. <strong>GitHub</strong> keeps you ahead.</a></h2>
              <div class="b_caption"><p class="b_lineclamp2">Whether you're scaling your development process or just learning how to code, GitHub is where you belong.</p></div>
            </li>
            <li class="b_algo"><h2><a href="https://direct.example.com/x">Direct Result</a></h2><div class="b_caption"><p>Direct snippet.</p></div></li>
            <li class="b_pag"></li>
          </ol>
        </body></html>
    """.trimIndent()

    private val emptyHtml = """
        <html><body>
          <ol id="b_results">
            <li class="b_no"><h1>There are no results for <strong>zxqwvbnmkjhgfdsaqwer</strong></h1><ul><li><span id="NRPRefSpan">Check your spelling or try different keywords</span></li></ul></li>
          </ol>
        </body></html>
    """.trimIndent()

    @Test
    fun `results parse with decoded urls, titles and snippets`() {
        val outcome = classifyBingResponse(200, resultsHtml, 10)
        assertTrue(outcome is BingOutcome.Results)
        val items = (outcome as BingOutcome.Results).items
        assertEquals(2, items.size)

        val first = items[0]
        // The ck/a click-tracker is resolved to the real destination via its `u` param.
        assertEquals("https://github.com/", first.url)
        assertTrue(first.title.contains("GitHub"))
        assertTrue(first.text.contains("where you belong"))

        assertEquals("https://direct.example.com/x", items[1].url)
    }

    @Test
    fun `limit is respected`() {
        val outcome = classifyBingResponse(200, resultsHtml, 1) as BingOutcome.Results
        assertEquals(1, outcome.items.size)
    }

    @Test
    fun `b_no container is a genuine empty`() {
        assertEquals(BingOutcome.Empty, classifyBingResponse(200, emptyHtml, 10))
    }

    @Test
    fun `the no-results phrase inside scripts does not empty a result page`() {
        val withScript = resultsHtml.replace("</body>", "<script>var s = \"There are no results\";</script></body>")
        assertTrue(classifyBingResponse(200, withScript, 10) is BingOutcome.Results)
    }

    @Test
    fun `unrecognised empty resolves to blocked`() {
        val outcome = classifyBingResponse(200, "<html><body>nothing here</body></html>", 10)
        assertTrue(outcome is BingOutcome.Blocked)
        assertEquals("unrecognised empty response", (outcome as BingOutcome.Blocked).reason)
    }

    @Test
    fun `blocked statuses are blocked`() {
        for (status in listOf(403, 429, 503, 500, 502)) {
            val outcome = classifyBingResponse(status, "<html><body></body></html>", 10)
            assertTrue("$status should be Blocked", outcome is BingOutcome.Blocked)
            assertEquals("http $status", (outcome as BingOutcome.Blocked).reason)
        }
    }

    @Test
    fun `resolveBingResultUrl decodes ck redirects and falls back to cite and raw href`() {
        assertEquals(
            "https://github.com/",
            resolveBingResultUrl("https://www.bing.com/ck/a?!&&p=abc&u=a1aHR0cHM6Ly9naXRodWIuY29tLw&ntb=1", "https://github.com"),
        )
        // No u param -> the cite URL wins.
        assertEquals(
            "https://github.com",
            resolveBingResultUrl("https://www.bing.com/ck/a?!&&p=abc", "https://github.com"),
        )
        // Nothing to decode -> raw href passes through.
        assertEquals("https://direct.example.com/x", resolveBingResultUrl("https://direct.example.com/x", null))
    }
}

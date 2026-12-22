package me.rerere.search.extract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class WebExtractorTest {

    private val articleHtml = """
        <html><head><title>Real Title</title>
        <meta name="description" content="A description.">
        <meta property="og:site_name" content="Example News">
        </head>
        <body>
          <nav><a href="/a">Nav One</a><a href="/b">Nav Two</a><a href="/c">Nav Three</a></nav>
          <header><a href="/x">Header link</a></header>
          <div class="sidebar"><a href="/ad1">Ad</a><a href="/ad2">Promo</a></div>
          <article class="post-content">
            <h1>The Heading</h1>
            <p>${"First paragraph with enough words to clear the length floor. ".repeat(6)}</p>
            <p>${"Second paragraph also long enough to matter for scoring purposes. ".repeat(6)}</p>
          </article>
          <footer><a href="/f">Footer</a></footer>
          <script>var x = 1;</script>
        </body></html>
    """.trimIndent()

    @Test
    fun `article mode returns prose and drops chrome`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)

        assertTrue(page.text.contains("First paragraph"))
        assertTrue(page.text.contains("Second paragraph"))
        assertFalse(page.text.contains("Nav One"))
        assertFalse(page.text.contains("Footer"))
        assertFalse(page.text.contains("var x = 1"))
    }

    @Test
    fun `article mode separates block elements`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)

        // The reference server ran headings into body text ("Big HeadingHello world").
        assertFalse(page.text.contains("The HeadingFirst"))
        assertTrue(page.text.contains("The Heading\n"))
    }

    @Test
    fun `metadata mode reads title description and site name`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.METADATA, 10_000, 0)

        assertEquals("Real Title", page.title)
        assertEquals("A description.", page.description)
        assertEquals("Example News", page.siteName)
        assertEquals("", page.text)
    }

    @Test
    fun `links mode resolves relative hrefs against the base url`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.LINKS, 10_000, 0)

        assertTrue(page.links.any { it.href == "https://example.com/a" && it.text == "Nav One" })
    }

    @Test
    fun `pagination reports next index and resumes without loss`() {
        val first = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 40, 0)
        assertTrue(first.truncated)
        assertEquals(40, first.nextStartIndex)

        val second = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 40, 40)
        val whole = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)
        assertEquals(whole.text.substring(0, 80), first.text + second.text)
    }

    @Test
    fun `final page is not marked truncated`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)
        assertFalse(page.truncated)
        assertNull(page.nextStartIndex)
    }

    @Test
    fun `start index past the end yields empty rather than throwing`() {
        val page = WebExtractor.extract(articleHtml, "https://example.com/p", ExtractMode.ARTICLE, 100, 99_999)
        assertEquals("", page.text)
        assertFalse(page.truncated)
    }

    @Test
    fun `link farm does not win over prose`() {
        val linkFarm = """
            <html><body>
              <div class="related">${"<a href='/x'>Some related link here</a>".repeat(60)}</div>
              <div class="entry-content"><p>${"Genuine article prose here. ".repeat(20)}</p></div>
            </body></html>
        """.trimIndent()

        val page = WebExtractor.extract(linkFarm, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)

        assertTrue(page.text.contains("Genuine article prose"))
        assertFalse(page.text.contains("Some related link here"))
    }

    @Test
    fun `page with no article container falls back to body text`() {
        val bare = "<html><body><p>${"Just body prose with no wrapper. ".repeat(10)}</p></body></html>"
        val page = WebExtractor.extract(bare, "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)
        assertTrue(page.text.contains("Just body prose"))
    }

    @Test
    fun `empty document yields empty text not a crash`() {
        val page = WebExtractor.extract("", "https://example.com/p", ExtractMode.ARTICLE, 10_000, 0)
        assertEquals("", page.text)
    }

    @Test
    fun `a list article's table is kept as Markdown rows under its header`() {
        // A Wikipedia list: every row links its hotel and city, so the article container is mostly
        // link text. It used to be skipped as a link farm and the short hatnote was read instead.
        val rows = (1..30).joinToString("") { n ->
            "<tr><td>$n</td><td><a href='/wiki/H$n'>Grand Hotel Number $n</a></td>" +
                "<td><a href='/wiki/LV'>Las Vegas Valley</a></td>" +
                "<td>6,852<sup class='reference'><a href='#cite-$n'>[$n]</a></sup></td></tr>"
        }
        val html = """
            <html><body>
              <div class="hatnote"><p>${"This page lists hotels by room count; see also casinos. ".repeat(5)}</p></div>
              <div class="mw-parser-output">
                <p>The largest hotels in the world by number of rooms, as of the latest survey.</p>
                <table class="wikitable"><tr><th>Rank</th><th>Hotel</th><th>City</th><th>Rooms</th></tr>$rows</table>
              </div>
            </body></html>
        """.trimIndent()

        val text = WebExtractor.extract(html, "https://en.wikipedia.org/wiki/List", ExtractMode.ARTICLE, 100_000, 0).text

        assertTrue(text, text.contains("| Rank | Hotel | City | Rooms |\n| --- | --- | --- | --- |"))
        assertTrue(text, text.contains("| 30 | Grand Hotel Number 30 | Las Vegas Valley | 6,852 |"))
        assertFalse("footnote markers are not content", text.contains("[30]"))
    }

    @Test
    fun `a sliver pick on a page with far more text reads the whole body`() {
        // A list whose items are mostly links is skipped as navigation; the short notice beside it
        // was all that came back (318 characters for a whole list page).
        val items = (1..60).joinToString("") { n ->
            "<li><a href='/h$n'>Grand Hotel and Casino Number $n of the Strip</a> – 3,000 rooms, opened 1990</li>"
        }
        val html = """
            <html><body>
              <div class="notice"><p>${"A notice about this list and how it is kept up to date. ".repeat(5)}</p></div>
              <div class="list"><ul>$items</ul></div>
            </body></html>
        """.trimIndent()

        val text = WebExtractor.extract(html, "https://example.com/list", ExtractMode.ARTICLE, 100_000, 0).text

        assertTrue(text, text.contains("Grand Hotel and Casino Number 59 of the Strip – 3,000 rooms, opened 1990"))
    }

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/pages/$name")!!.bufferedReader().use { it.readText() }

    private fun read(html: String, mode: ExtractMode = ExtractMode.ARTICLE): String =
        WebExtractor.extract(html, "https://example.com/p", mode, 100_000, 0).text

    @Test
    fun `a story in a div with line breaks keeps every paragraph in order`() {
        // Only the listed tags were read, so one paragraph tag below the story hid the story.
        val expected = """
            Lighthouse keeper wins chess cup

            The keeper of the Harbour Point lighthouse won the island chess cup on Sunday, beating forty-one other players over three days.

            She learned the game from her uncle, who kept the same lighthouse before her, and says she still plays by radio in the winter.

            The next cup is planned for the spring, when the ferry runs again and the mainland players can come over.

            Share this
        """.trimIndent()

        assertEquals(expected, read(fixture("div-story.html")))
        assertEquals(expected, read(fixture("div-story.html"), ExtractMode.TEXT))
    }

    @Test
    fun `a table or code inside a figure is kept and a picture's caption is not`() {
        val text = read(fixture("wordpress-table.html"))

        assertTrue(text, text.contains("| Kettle | Seconds | Price |\n| --- | --- | --- |"))
        assertTrue(text, text.contains("| Alder 2 | 152 | 39 |"))
        assertTrue(text, text.contains("| Birch Mini | 187 |  |"))
        assertTrue(text, text.contains("Average of three runs"))
        assertTrue(text, text.contains("litres * 4186 * degrees"))
        assertFalse(text, text.contains("Photo: the author"))
    }

    @Test
    fun `a page wrapped in one form is read, without its pick lists`() {
        val expected = """
            Opening hours of the permit office

            The permit office is open from Monday to Thursday between 09:00 and 16:00. On Friday it closes at noon.

            Bring the signed form and one proof of address. Copies are accepted for renewals only.

            The fee is 25 and is paid by card at the desk. A renewal takes about two weeks.
        """.trimIndent()

        assertEquals(expected, read(fixture("aspnet-form.html")))
    }

    @Test
    fun `a search box and a newsletter form are still dropped`() {
        val html = """
            <html><body><div class="content">
              <form action="/search"><label>Search the site</label><input name="q"></form>
              <p>${"The ferry to the island leaves twice a day in summer. ".repeat(12)}</p>
              <form class="signup"><p>${"Get the harbour letter every Friday, free of charge. ".repeat(4)}</p><input name="mail"></form>
            </div></body></html>
        """.trimIndent()

        for (mode in listOf(ExtractMode.ARTICLE, ExtractMode.TEXT)) {
            val text = read(html, mode)
            assertTrue(text, text.contains("The ferry to the island"))
            assertFalse(text, text.contains("Search the site"))
            assertFalse(text, text.contains("harbour letter"))
        }
    }

    @Test
    fun `a page that is only a search box is still reported as empty`() {
        // Callers render a page on the phone when its markup holds no text.
        val shell = "<html><body><div id='app'></div><form><label>Search the site</label><input name='q'></form></body></html>"
        assertEquals("", read(shell))
        assertEquals("", read(shell, ExtractMode.TEXT))
    }

    @Test
    fun `a loose run of links is a menu in article mode and kept in text mode`() {
        val article = read(fixture("link-menu.html"))
        assertFalse(article, article.contains("Apples"))
        assertFalse(article, article.contains("Next guide"))
        assertTrue("a sentence with a link in it is prose", article.contains("See which saw to use before you start"))
        assertTrue("text after an unclosed bookmark is prose", article.contains("In summer only shorten the long new shoots"))

        val all = read(fixture("link-menu.html"), ExtractMode.TEXT)
        assertTrue(all, all.contains("Apples | Pears | Plums | Tools"))
        assertTrue(all, all.contains("Next guide: storing pears"))
    }

    @Test
    fun `one line break is a space and two are a paragraph`() {
        val html = "<html><body><div>Bring a lamp<br>and a rope.<br> <br/>Meet at the pier.<br><br><br>Wear boots.<p>Thanks</p></div></body></html>"
        assertEquals("Bring a lamp and a rope.\n\nMeet at the pier.\n\nWear boots.\n\nThanks", read(html))
    }

    @Test
    fun `twenty thousand nested divs are read without a stack overflow`() {
        val html = "<div>".repeat(20_000) + "Water at the bottom of the well." + "</div>".repeat(20_000)
        assertEquals("Water at the bottom of the well.", read(html))
        assertEquals("Water at the bottom of the well.", read(html, ExtractMode.TEXT))
    }

    @Test
    fun `a list page made of divs keeps its links`() {
        val items = (1..40).joinToString("") { "<div class='row'><a href='/s$it'>Harbour story number $it</a></div>" }
        val text = read("<html><body><div>$items</div><div>All rights reserved</div></body></html>")
        assertTrue(text, text.contains("Harbour story number 1\n\nHarbour story number 2"))
        assertTrue(text, text.contains("Harbour story number 40"))
    }

    @Test
    fun `a listing under a heading keeps its item names beside their prices`() {
        // Each card is a link around the name, with the price after it. The names were dropped as a
        // menu, so the page read as a list of prices.
        val text = read(fixture("listing.html"))
        assertTrue(text, text.startsWith("Garden lanterns\n\nCopper lantern\n\n10.99\n\nIn stock\n\nPaper star\n\n20.99"))
        assertTrue(text, text.endsWith("Window wreath\n\n120.99\n\nBack in spring"))
        assertFalse("the menu above it is still a menu", text.contains("Lamps"))
    }

    @Test
    fun `hidden and fallback text outside the listed blocks is not page text`() {
        val html = "<html><body><h1>Clip</h1><p>The boat leaves.</p>" +
            "<div>Loose line.<video><source src='a.mp4'>Your browser cannot play this.</video></div>" +
            "<div hidden>Loading<p>Read before too</p></div><textarea>typed</textarea><div>After.</div></body></html>"
        assertEquals("Clip\n\nThe boat leaves.\n\nLoose line.\n\nRead before too\n\nAfter.", read(html))
        // A page made only of divs was always read whole, a hidden tab included.
        assertEquals("First panel\n\nSecond panel", read("<html><body><div>First panel</div><div hidden>Second panel</div></body></html>"))
    }

    @Test
    fun `an article that is hidden until a script shows it keeps its loose text`() {
        val first = "The keeper of the lighthouse won the island chess cup on Sunday, beating forty-one players over three days of play."
        val second = "She learned the game from her uncle, who kept the same lighthouse before her and still plays by radio."
        val html = "<html><body><article hidden><h1>Chess cup</h1>$first<br><br>$second<div hidden>Loading</div></article></body></html>"
        assertEquals("Chess cup\n\n$first\n\n$second", read(html))
        assertEquals(
            "Questions\n\nWhen does it open?\n\nAt nine.",
            read("<html><body><h1>Questions</h1><div>When does it open?</div><div hidden='until-found'>At nine.</div></body></html>"),
        )
    }

    @Test
    fun `a page of listed blocks comes out exactly as before`() {
        // Research matches quotes against this text, so a page that was read well must not change.
        val html = """
            <html><body><article>
              <h2>Packing list</h2>
              <p>Take <b>one</b> warm coat<br>and <a href="/hats">a hat</a>.</p>
              <ul><li><a href="/a">Lamp</a></li><li>Rope <ul><li>ten metres</li></ul></li></ul>
              <blockquote><p>Never go alone.</p><p>Tell the harbour.</p></blockquote>
              <pre>on  = 1
            off = 0</pre>
              <table><tr><td><table><tr><td>Tide</td><td>04:10</td></tr></table></td><td><p>Low</p></td></tr></table>
              <dl><dt>Pier</dt><dd>The long one</dd></dl>
            </article></body></html>
        """.trimIndent()

        assertEquals(
            "Packing list\n\nTake one warm coat and a hat.\n\nLamp\n\nRope ten metres\n\n" +
                "Never go alone. Tell the harbour.\n\non  = 1\noff = 0\n\n| Tide 04:10 | Low |\n\n" +
                "Pier\n\nThe long one",
            read(html),
        )
    }
}

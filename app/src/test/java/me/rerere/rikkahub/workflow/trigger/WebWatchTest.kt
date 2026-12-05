package me.rerere.rikkahub.workflow.trigger

import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebWatchTest {

    @Test
    fun `a feed becomes one line per item so a new post is one new line`() {
        val feed = """<?xml version="1.0"?><rss><channel><title>Blog</title>
            <item><title>First post</title><link>https://x.dev/1</link></item>
            <item><title>Second post</title><link>https://x.dev/2</link></item>
            </channel></rss>"""
        assertEquals("First post https://x.dev/1\nSecond post https://x.dev/2", watchedText(feed, "application/rss+xml"))
        val atom = """<feed xmlns="http://www.w3.org/2005/Atom"><entry><title>Release 2.0</title><link href="https://x.dev/r2"/></entry></feed>"""
        assertEquals("Release 2.0 https://x.dev/r2", watchedText(atom, null))
    }

    @Test
    fun `a page becomes its visible text without scripts or navigation`() {
        val page = """<html><head><script>var x = 1;</script></head><body>
            <nav>Home About</nav><h1>Laptop X</h1><p>Price: 549 USD</p><footer>(c) shop</footer></body></html>"""
        val text = watchedText(page, "text/html")
        assertTrue(text, text.contains("Laptop X") && text.contains("Price: 549 USD"))
        assertFalse(text, text.contains("var x") || text.contains("Home About") || text.contains("(c) shop"))
    }

    @Test
    fun `only new lines count as the change`() {
        assertEquals(listOf("Price: 499 USD"), addedLines("Laptop X\nPrice: 549 USD", "Laptop X\nPrice: 499 USD"))
        assertTrue(addedLines("a\nb", "b\na").isEmpty())
        assertEquals(2, addedLines("", (1..10).joinToString("\n"), limit = 2).size)
    }

    @Test
    fun `the judge prompt carries the instruction and the new text`() {
        val prompt = buildWatchJudgePrompt("https://shop.example/x", "tell me if it drops under 500", listOf("Price: 499 USD"))
        assertTrue(prompt.contains("tell me if it drops under 500") && prompt.contains("- Price: 499 USD") && prompt.contains("\"matters\""))
    }

    @Test
    fun `a web_watch trigger parses and its limits are checked`() {
        fun parse(trigger: String) = WorkflowJson.parse(
            """{"name":"n","trigger":$trigger,"actions":[{"tool":"wait","args":{"seconds":1}}]}""",
            emptySet(),
        )
        val ok = parse("""{"type":"web_watch","params":{"url":"https://shop.example/x","every_minutes":30,"instruction":"price under 500"}}""")
        val spec = (ok as WorkflowJson.ParseResult.Ok).definition.trigger as TriggerSpec.WebWatch
        assertEquals(30, spec.everyMinutes)
        assertEquals("price under 500", spec.instruction)
        assertTrue(parse("""{"type":"web_watch","params":{"url":"http://shop.example/x"}}""") is WorkflowJson.ParseResult.Err)
        assertTrue(parse("""{"type":"web_watch","params":{"url":"https://shop.example/x","every_minutes":5}}""") is WorkflowJson.ParseResult.Err)
    }

    @Test
    fun `a page is decoded in its own charset`() {
        val cp1251 = charset("windows-1251")
        val body = "<p>Цена: 549 манат</p>"
        assertEquals(body, decodePage(body.toByteArray(cp1251), "text/html; charset=windows-1251"))
        val declared = """<html><head><meta charset="windows-1251"></head><body><p>Цена</p></body></html>"""
        assertEquals(declared, decodePage(declared.toByteArray(cp1251), "text/html"))
        assertEquals("Qiymət", decodePage("Qiymət".toByteArray(Charsets.UTF_8), null))
    }

    @Test
    fun `a failing watcher speaks once, at the threshold`() {
        assertFalse(shouldReportWatchFailure(WATCH_FAILURE_REPORT_AT - 1))
        assertTrue(shouldReportWatchFailure(WATCH_FAILURE_REPORT_AT))
        assertFalse(shouldReportWatchFailure(WATCH_FAILURE_REPORT_AT + 1))
    }

    @Test
    fun `the judge is asked at most 24 times a day`() {
        // A page that changes on every 15-minute check asked the model up to 96 times a day.
        var state: JudgeDay? = null
        fun takeJudge(today: String): Boolean = nextJudge(state, today)?.also { state = it } != null

        assertEquals(24, JUDGE_PER_DAY)
        repeat(24) { assertTrue("call ${it + 1}", takeJudge("2026-11-30")) }
        assertFalse("the 25th waits for tomorrow", takeJudge("2026-11-30"))
        assertTrue("a new day starts again", takeJudge("2026-12-01"))
    }
}

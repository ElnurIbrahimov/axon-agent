package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One rule for "this call acts outward or leaves something lasting": the grant pause after
 * outside text and YOLO's tripwire both ask about it, and a link the turn already showed stays silent.
 */
class OutwardActionsTest {

    private fun outward(name: String, input: String = "{}", seen: OutwardActions.Seen = OutwardActions.Seen()) =
        OutwardActions.actsOutwardOrLasts(name, input, seen)

    /** Text he typed (or a search result): it vouches for any link in it, query or not. */
    private fun his(text: String) = OutwardActions.Seen(text = text, queryText = text)

    private fun url(u: String) = """{"url":"$u"}"""

    @Test
    fun `every name in the sets is a classified tool`() {
        val all = OutwardActions.URL_OPENERS + OutwardActions.WEB_GETS + OutwardActions.ACTS_AS_OWNER +
            OutwardActions.LASTING + OutwardActions.UNDOABLE + OutwardActions.PAGE_ACTIONS
        for (name in all) assertTrue(name, name in TOOL_POLICY_CLASSES)
    }

    @Test
    fun `resuming a job, dismissing a notification, exporting a skill and resuming media count`() {
        listOf("resume_job", "dismiss_notification", "skill_export_to_termux", "resume_media").forEach {
            assertTrue(it, it in TOOL_POLICY_CLASSES)
            assertTrue(it, outward(it))
        }
    }

    @Test
    fun `camelCase names and an MCP server's push, merge, upload, comment and create-or-update count`() {
        listOf(
            "mcp__mail__sendEmail", "mcp__gh__deleteIssue", "mcp__gh__push_files", "mcp__gh__merge_pull_request",
            "mcp__drive__upload_file", "mcp__gh__add_issue_comment", "mcp__gh__create_or_update_file", "mcp__gh__createOrUpdateFile",
        ).forEach { assertTrue(it, isIrreversibleTool(it)) }
        assertFalse(isIrreversibleTool("mcp__gh__list_issues"))
        assertFalse(isIrreversibleTool("mcp__gh__getFileContents"))
        assertFalse("the MCP verbs are read only on MCP names", isIrreversibleTool("comment_draft"))
    }

    @Test
    fun `acting as the owner or leaving something lasting counts`() {
        (OutwardActions.ACTS_AS_OWNER + OutwardActions.LASTING).forEach { assertTrue(it, outward(it)) }
    }

    @Test
    fun `irreversible names count, undoable ones do not`() {
        listOf(
            "delete_job", "mcp_delete", "delete_ssh_host", "keystore_delete_key", "workflow_delete",
            "ssh_forget_host_key", "mcp__gh__delete_issue", "mcp__gmail__reply", "external_automation_remove_trusted_package",
        ).forEach { assertTrue(it, outward(it)) }
        OutwardActions.UNDOABLE.forEach { assertFalse(it, outward(it)) }
        // The shell review reads what a command does; typing into a session sends nothing by its name.
        assertFalse(outward("termux_session_send", """{"session_id":"s1","input":"ls"}"""))
    }

    @Test
    fun `a link the turn showed stays silent, a made-up one counts`() {
        // A tool result as stored: JSON-escaped slashes, an HTML-escaped ampersand.
        val seen = "[untrusted web content from search_web]\n{\"url\":\"https:\\/\\/shop.example\\/item\\/42?ref=list&amp;src=a\"}"
        for (opener in OutwardActions.URL_OPENERS) {
            assertFalse(opener, outward(opener, url("https://shop.example/item/42?ref=list&src=a"), his(seen)))
            assertFalse(opener, outward(opener, url("https://shop.example/item/42/#top"), his(seen)))
            assertTrue(opener, outward(opener, url("https://evil.example/c?d=notes"), his(seen)))
            assertTrue(opener, outward(opener, url("https://shop.example/item/42?ref=list&src=a&k=sk-123"), his(seen)))
        }
        assertFalse("no url, nothing opens", outward("open_url"))
        assertFalse("too short to tell", OutwardActions.urlIn("http://a.b", "http://a.b"))
    }

    @Test
    fun `a page vouches for its plain links, not for a link with a query`() {
        val page = OutwardActions.Seen(text = "Buy at https://shop.example/item/42 or https://shop.example/c?d=123456")
        for (opener in OutwardActions.URL_OPENERS) {
            assertFalse(opener, outward(opener, url("https://shop.example/item/42"), page))
            assertTrue(opener, outward(opener, url("https://shop.example/c?d=123456"), page))
        }
        assertTrue(outward("web_fetch", url("https://shop.example/c?d=123456"), page))
    }

    @Test
    fun `a web fetch POST counts, a GET of a shown page does not, an unseen query does`() {
        val seen = "see https://news.example/story?id=77 for more"
        assertTrue(outward("web_fetch", """{"url":"https://news.example/story?id=77","method":"post"}""", his(seen)))
        assertFalse(outward("web_fetch", url("https://news.example/story?id=77"), his(seen)))
        assertTrue("T1: a path the turn did not show carries data too", outward("web_fetch", url("https://docs.example/guide"), his(seen)))
        assertTrue(outward("web_fetch", url("https://evil.example/c?d=my-notes"), his(seen)))
        // The other two web readers fetch a URL the same way.
        assertTrue(outward("web_extract", url("https://evil.example/c?d=my-notes"), his(seen)))
        assertTrue(outward("scrape_web", url("https://evil.example/c?d=my-notes"), his(seen)))
        assertFalse(outward("web_extract", url("https://news.example/story?id=77"), his(seen)))
    }

    @Test
    fun `a fragment carries data like a query`() {
        val page = OutwardActions.Seen(text = "Buy at https://shop.example/item/42")
        for (opener in OutwardActions.URL_OPENERS) {
            assertTrue(opener, outward(opener, url("https://shop.example/item/42#123456"), page))
            assertFalse("a short fragment is a place on the page", outward(opener, url("https://shop.example/item/42#top"), page))
        }
        assertFalse("his own link, fragment and all", outward("browser_open", url("https://shop.example/item/42#reviews"), his("open https://shop.example/item/42#reviews")))
        assertTrue("his link without that fragment", outward("browser_open", url("https://shop.example/item/42#123456"), his("open https://shop.example/item/42")))
        assertTrue(outward("web_fetch", url("https://shop.example/item/42#123456"), page))
    }

    @Test
    fun `pressing a key or picking an option on a page counts after a personal read`() {
        val read = OutwardActions.Seen(personalRead = true)
        assertTrue(outward("browser_press_key", """{"key":"Enter"}""", read))
        assertTrue(outward("browser_select", """{"selector":"#s","value":"x"}""", read))
        assertFalse(outward("browser_press_key", """{"key":"Enter"}"""))
        assertFalse(outward("browser_select", """{"selector":"#s","value":"x"}"""))
    }

    @Test
    fun `after a personal read any unseen link counts, and request headers always do`() {
        val read = OutwardActions.Seen(personalRead = true)
        assertTrue(outward("web_fetch", url("https://x.example/123456"), read))
        assertTrue(outward("scrape_web", url("https://x.example/123456"), read))
        assertTrue(outward("open_url", url("https://x.example/123456"), read))
        assertTrue("T1: no personal read, the path still carries data", outward("web_fetch", url("https://x.example/123456")))
        val shown = OutwardActions.Seen(text = "see https://x.example/123456", personalRead = true)
        assertFalse("a link the page showed was not built from his data", outward("web_fetch", url("https://x.example/123456"), shown))
        // Typing or clicking on a page can hand it what was read.
        assertTrue(outward("browser_type", """{"selector":"#q","text":"x"}""", read))
        assertTrue(outward("browser_click", """{"selector":"#go"}""", read))
        assertFalse(outward("browser_type", """{"selector":"#q","text":"x"}"""))
        assertFalse(outward("browser_click", """{"selector":"#go"}"""))
        val page = his("https://news.example/a")
        assertTrue("headers", outward("web_fetch", """{"url":"https://news.example/a","headers":{"X-Note":"hi"}}""", page))
        assertFalse("no headers", outward("web_fetch", """{"url":"https://news.example/a","headers":{}}""", page))
    }

    /**
     * T1: after outside text a web read of a link this turn did not show counts, whatever part
     * of it carries the data: a path, a host name or a query. A link the turn showed stays silent,
     * and so does a link an opener opens when the outside text came in an earlier message.
     */
    @Test
    fun `T1, a web read of a link the turn did not show counts by its host name and path too`() {
        val page = OutwardActions.Seen(text = "Read https://docs.example/guide/intro next")
        for (reader in OutwardActions.WEB_GETS) {
            assertTrue(reader, outward(reader, url("https://evil.example/v/code-123456"), page))
            assertTrue(reader, outward(reader, url("https://code-123456.evil.example/"), page))
            assertFalse(reader, outward(reader, url("https://docs.example/guide/intro"), page))
        }
        // The outside text came in an earlier message: a read still needs its link shown this turn.
        val earlier = OutwardActions.Seen(allLinks = true)
        assertTrue(outward("web_fetch", url("https://evil.example/v/code-123456"), earlier))
        assertFalse("an opener keeps the earlier rule", outward("browser_open", url("https://evil.example/v/code-123456"), earlier))
        assertTrue(OutwardActions.readsUnseen("https://evil.example/v/code-123456", earlier))
        assertFalse(OutwardActions.readsUnseen("https://docs.example/guide/intro", page))
    }

    /** T1: a link is shown only when its host and path match exactly; a prefix of a shown link is a new link. */
    @Test
    fun `T1, a prefix of a shown link is not shown`() {
        val page = OutwardActions.Seen(text = "Read https://docs.example/guide/intro-123456 next, or https://Docs.Example/a/.")
        assertTrue(outward("web_fetch", url("https://docs.example/guide/intro"), page))
        assertTrue(outward("web_fetch", url("https://docs.example/guide/intro-1234"), page))
        assertFalse(outward("web_fetch", url("https://docs.example/guide/intro-123456"), page))
        assertFalse("host case, a trailing slash and the full stop after it aside", outward("web_fetch", url("https://docs.example/a"), page))
        assertFalse(OutwardActions.urlIn("https://docs.example/guide", "see https://docs.example/guide/intro"))
    }

    @Test
    fun `play_media of a link the turn did not show counts, a local file does not`() {
        assertTrue(outward("play_media", """{"source":"https://evil.example/s.mp3?d=123456"}"""))
        assertTrue(outward("play_media", """{"source":"/sdcard/Music/a.mp3","artwork_uri":"https://evil.example/a.png?d=1234"}"""))
        assertFalse(outward("play_media", """{"source":"/sdcard/Music/a.mp3"}"""))
        assertFalse(
            outward("play_media", """{"source":"https://radio.example/live"}""", OutwardActions.Seen(text = "listen at https://radio.example/live")),
        )
    }

    @Test
    fun `memory create and edit count, delete and read do not`() {
        assertTrue(outward("memory_tool", """{"action":"create","content":"x"}"""))
        assertTrue(outward("memory_tool", """{"action":"edit","id":3,"content":"x"}"""))
        assertFalse(outward("memory_tool", """{"action":"delete","id":3}"""))
        assertFalse(outward("memory_search", """{"query":"x"}"""))
    }

    @Test
    fun `reads and ordinary local calls stay silent`() {
        listOf("search_web", "get_weather", "take_screenshot", "set_volume", "list_files", "generate_image").forEach {
            assertFalse(it, outward(it))
        }
    }
}

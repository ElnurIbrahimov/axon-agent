package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R2.4 - a page that will not read is tried as an open-access copy, then an archived copy. */
class ResearchReadFallbackTest {

    private fun source(url: String) = ResearchSource("s1abcd", "Title", url, url.substringAfter("//").substringBefore('/'))

    /** Fake reader: pages in [pages] read, everything else fails like a bot wall. */
    private fun reader(pages: Map<String, String>, asked: MutableList<String> = mutableListOf()): suspend (ResearchSource) -> ResearchSource =
        { s ->
            asked += s.url
            pages[s.url]?.let { s.copy(text = it) } ?: s.copy(readError = "http_403")
        }

    @Test
    fun `a page that reads directly never asks for a copy`() = runBlocking {
        val lookups = mutableListOf<String>()
        val read = readWithFallbacks(
            source("https://ok.example/a"),
            reader(mapOf("https://ok.example/a" to "body")),
            lookup = { lookups += it; null },
        )
        assertEquals("body", read.text)
        assertNull(read.readVia)
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun `a blocked paper reads from its open-access copy and keeps its own link`() = runBlocking {
        val url = "https://onlinelibrary.wiley.com/doi/full/10.1002/anie.202012345"
        val read = readWithFallbacks(
            source(url),
            reader(mapOf("https://europepmc.org/articles/PMC123" to "paper text")),
            lookup = { api ->
                if (api == "https://api.openalex.org/works/doi:10.1002/anie.202012345") {
                    """{"open_access":{"is_oa":true,"oa_url":"https://europepmc.org/articles/PMC123"}}"""
                } else {
                    null
                }
            },
        )
        assertEquals("paper text", read.text)
        assertEquals("open_access", read.readVia)
        assertEquals(url, read.url)
        assertNull(read.readError)
    }

    @Test
    fun `a dead page reads from the archive, labelled with the snapshot date`() = runBlocking {
        val url = "https://gone.example/post"
        val asked = mutableListOf<String>()
        val read = readWithFallbacks(
            source(url),
            reader(mapOf("https://web.archive.org/web/20240305101500id_/https://gone.example/post" to "old body"), asked),
            lookup = { api ->
                if (api.startsWith("https://archive.org/wayback/available?url=")) {
                    """{"archived_snapshots":{"closest":{"status":"200","available":true,
                        "url":"http://web.archive.org/web/20240305101500/https://gone.example/post","timestamp":"20240305101500"}}}"""
                } else {
                    null
                }
            },
        )
        assertEquals("archive", read.readVia)
        assertEquals(url, read.url)
        assertTrue(read.text.orEmpty(), read.text.orEmpty().startsWith("[Archived copy from 2024-03-05]"))
        assertTrue(read.text.orEmpty().endsWith("old body"))
    }

    @Test
    fun `no copy anywhere keeps the original failure`() = runBlocking {
        val read = readWithFallbacks(
            source("https://gone.example/post"),
            reader(emptyMap()),
            lookup = { """{"archived_snapshots":{}}""" },
        )
        assertEquals("http_403", read.readError)
        assertNull(read.readVia)
    }

    @Test
    fun `refused addresses are never retried through a copy`() = runBlocking {
        val lookups = mutableListOf<String>()
        val read = readWithFallbacks(
            source("http://192.168.1.1/admin"),
            { it.copy(readError = "blocked_private_address: 192.168.1.1") },
            lookup = { lookups += it; null },
        )
        assertTrue(read.readError.orEmpty().startsWith("blocked_private_address"))
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun `dois are found in publisher links`() {
        assertEquals("10.1002/anie.202012345", doiInUrl("https://onlinelibrary.wiley.com/doi/full/10.1002/anie.202012345"))
        assertEquals("10.1007/s00134-020-06294-x", doiInUrl("https://link.springer.com/content/pdf/10.1007/s00134-020-06294-x.pdf"))
        assertEquals("10.1056/nejmoa2034577", doiInUrl("https://doi.org/10.1056/NEJMoa2034577"))
        assertNull(doiInUrl("https://example.com/blog/2020/10/post"))
    }

    @Test
    fun `a slow page gets its archived copy tried alongside`() = kotlinx.coroutines.test.runTest {
        // R6.9: the copies were tried only after the direct read failed, so a stalled server held
        // them back for the whole read timeout.
        val url = "https://slow.example/post"
        val read = readWithFallbacks(
            source(url),
            read = { s ->
                if (s.url == url) {
                    kotlinx.coroutines.delay(60_000)
                    s.copy(text = "late body")
                } else {
                    s.copy(text = "old body")
                }
            },
            lookup = { api ->
                if (api.startsWith("https://archive.org/wayback/available?url=")) {
                    """{"archived_snapshots":{"closest":{"status":"200","available":true,
                        "url":"http://web.archive.org/web/20240305101500/https://slow.example/post","timestamp":"20240305101500"}}}"""
                } else {
                    null
                }
            },
        )
        assertEquals("archive", read.readVia)
        assertTrue("took ${testScheduler.currentTime} ms", testScheduler.currentTime < 20_000)
    }
}

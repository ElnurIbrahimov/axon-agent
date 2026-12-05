package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R3.1 - search_web reads the top result pages and returns their best passages. */
class SearchPageReadsTest {

    private fun item(url: String) = JsonObject(mapOf("title" to JsonPrimitive("t"), "url" to JsonPrimitive(url), "text" to JsonPrimitive("caption")))

    private val filler = (1..12).joinToString("\n\n") { "Paragraph $it talks about gardening, soil and weather in general terms." }

    @Test
    fun `the passage that answers the query comes back, not the page top`() = runBlocking {
        val page = filler + "\n\nThe Eiffel Tower is 330 metres tall since the 2022 antenna." + "\n\n" + filler
        val out = withPagePassages("eiffel tower height", listOf(item("https://a.example/1")), read = { page })
        val passages = out.single()["passages"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(passages.any { "330 metres" in it })
        assertEquals("caption", out.single()["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `only the first pages are read and a failed read keeps the caption`() = runBlocking {
        val asked = mutableListOf<String>()
        val items = (1..6).map { item("https://a.example/$it") }
        val out = withPagePassages("soil", items, read = { url ->
            asked += url
            if (url.endsWith("/2")) null else filler
        }, pages = 3)
        assertEquals(listOf("https://a.example/1", "https://a.example/2", "https://a.example/3"), asked.sorted())
        assertTrue("passages" in out[0])
        assertFalse("passages" in out[1])
        assertTrue("passages" in out[2])
        assertNull(out[3]["passages"])
        assertEquals(6, out.size)
    }

    @Test
    fun `a page that hangs is dropped at the timeout and the others still come back`() = runBlocking {
        val items = listOf(item("https://slow.example/"), item("https://fast.example/"))
        val out = withPagePassages("soil", items, read = { url ->
            if ("slow" in url) awaitCancellation() else filler
        }, timeoutMs = 200)
        assertNull(out[0]["passages"])
        assertTrue("passages" in out[1])
    }

    @Test
    fun `items without a web link are never read`() = runBlocking {
        val asked = mutableListOf<String>()
        val out = withPagePassages("soil", listOf(item("file:///sdcard/x"), item("")), read = { asked += it; filler })
        assertTrue(asked.isEmpty())
        assertEquals(2, out.size)
    }
}

package me.rerere.search

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Free-search round (Phase A) pins: TTL expiry, LRU eviction, key isolation
 * (service id + result size + canonical param order) and the cache-input rules
 * (only non-empty successes ever serve; empties are never stored).
 */
class SearchResultCacheTest {

    private var clock = 0L
    private val cache = SearchResultCache(ttlMillis = 1_000L, maxEntries = 32, now = { clock })

    private fun result(title: String) = SearchResult(
        items = listOf(
            SearchResult.SearchResultItem(title = title, url = "https://e.com/$title", text = "snippet")
        ),
    )

    private fun key(id: Uuid, size: Int = 10, query: String = "q", fingerprint: Int = 7) =
        SearchResultCache.cacheKeyFor(
            serviceId = id,
            resultSize = size,
            params = buildJsonObject { put("query", query) },
            optionsFingerprint = fingerprint,
        )

    @Test
    fun `hit within ttl returns the stored result`() {
        val id = Uuid.random()
        cache.put(key(id), result("a"))
        clock += 999
        val hit = cache.get(key(id))
        assertNotNull(hit)
        assertEquals("a", hit!!.items.single().title)
    }

    @Test
    fun `entry expires at the ttl boundary`() {
        val id = Uuid.random()
        cache.put(key(id), result("a"))
        clock += 1_000
        assertNull(cache.get(key(id)))
        assertEquals(0, cache.size())
    }

    @Test
    fun `lru evicts the least recently used entry at capacity`() {
        val small = SearchResultCache(ttlMillis = 60_000L, maxEntries = 2, now = { clock })
        val a = Uuid.random()
        val b = Uuid.random()
        val c = Uuid.random()
        small.put(key(a), result("a"))
        small.put(key(b), result("b"))
        assertNotNull(small.get(key(a))) // touch a, so b becomes the LRU entry
        small.put(key(c), result("c"))
        assertNull(small.get(key(b)))
        assertNotNull(small.get(key(a)))
        assertNotNull(small.get(key(c)))
    }

    @Test
    fun `service id and result size are part of the key`() {
        val a = Uuid.random()
        val b = Uuid.random()
        assertNotEquals(key(a), key(b))
        assertNotEquals(key(a, size = 5), key(a, size = 10))
        cache.put(key(a, size = 5), result("five"))
        assertNull(cache.get(key(a, size = 10)))
    }

    @Test
    fun `canonical key ignores param ordering`() {
        val id = Uuid.random()
        val one = SearchResultCache.cacheKeyFor(
            id, 10, buildJsonObject { put("query", "x"); put("recency", "day") }, 7,
        )
        val two = SearchResultCache.cacheKeyFor(
            id, 10, buildJsonObject { put("recency", "day"); put("query", "x") }, 7,
        )
        assertEquals(one, two)
    }

    @Test
    fun `param values cannot impersonate other params`() {
        // deep-10 09-F5 - the raw "k=v&k=v" concatenation collided: a value containing the
        // serialized form of another parameter produced the SAME key and served a result
        // fetched for a different query within the TTL.
        val id = Uuid.random()
        val one = SearchResultCache.cacheKeyFor(
            id, 10, buildJsonObject { put("query", "x&recency=day") }, 7,
        )
        val two = SearchResultCache.cacheKeyFor(
            id, 10, buildJsonObject { put("query", "x"); put("recency", "day") }, 7,
        )
        assertNotEquals(one, two)
    }

    @Test
    fun `provider options fingerprint is part of the key`() {
        // Follow-up (L3-F2) - editing a provider keeps its id, so an options change
        // (region/language/depth/...) must not serve the pre-edit result set.
        val id = Uuid.random()
        val a = SearchResultCache.cacheKeyFor(id, 10, buildJsonObject { put("query", "x") }, 1)
        val b = SearchResultCache.cacheKeyFor(id, 10, buildJsonObject { put("query", "x") }, 2)
        assertNotEquals(a, b)
    }

    @Test
    fun `empty results are never cached`() {
        val id = Uuid.random()
        cache.put(key(id), SearchResult(items = emptyList()))
        assertNull(cache.get(key(id)))
        assertEquals(0, cache.size())
    }

    @Test
    fun `answer-only results are cached`() {
        // Ten-lens 2026-10-11 L3-07 - an answer with no items is a real answer; caching it
        // stops a repeat query from being re-billed.
        val id = Uuid.random()
        cache.put(key(id), SearchResult(items = emptyList(), answer = "42"))
        clock += 1
        assertEquals("42", cache.get(key(id))!!.answer)
    }

    @Test
    fun `stored fetch time survives a cached serve`() {
        val id = Uuid.random()
        cache.put(key(id), result("a").copy(retrievedAt = "2026-09-30T00:00:00Z"))
        clock += 1
        assertEquals("2026-09-30T00:00:00Z", cache.get(key(id))!!.retrievedAt)
    }

    @Test
    fun `clear empties the cache`() {
        val id = Uuid.random()
        cache.put(key(id), result("a"))
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get(key(id)))
    }
}

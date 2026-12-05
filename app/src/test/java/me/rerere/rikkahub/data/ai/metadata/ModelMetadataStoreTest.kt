package me.rerere.rikkahub.data.ai.metadata

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelMetadataStoreTest {

    private var now = 1_000_000L

    private fun tempFile() = File(Files.createTempDirectory("model-meta").toFile(), "metadata.json")

    private fun storeWith(source: ModelMetadataSource, file: File = tempFile()) =
        ModelMetadataStore(client = source, file = file, clock = { now })

    private val sample = mapOf(
        "deepseek/deepseek-v4-flash" to ModelMetadata(id = "deepseek-v4-flash", contextLength = 1_000_000),
    )

    @Test
    fun `refresh publishes and persists the snapshot`() = runBlocking {
        val file = tempFile()
        val store = storeWith({ sample }, file)
        val result = store.refresh(listOf("DeepSeek"))

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrNull())
        assertEquals(sample, store.cache.value.entries)
        assertEquals(sample, ModelMetadataRuntime.cache.entries)

        val reloaded = ModelMetadataStore(client = { sample }, file = file, clock = { now })
        assertEquals(sample, reloaded.cache.value.entries)
    }

    @Test
    fun `refresh failure returns failure and keeps previous cache`() = runBlocking {
        var fail = false
        val store = storeWith({ if (fail) throw IllegalStateException("boom") else sample })
        store.refresh(listOf("DeepSeek"))
        fail = true
        val result = store.refresh(listOf("DeepSeek"))
        assertTrue(result.isFailure)
        assertEquals(sample, store.cache.value.entries)
    }

    @Test
    fun `unknown providers fail without touching the cache`() = runBlocking {
        val store = storeWith({ sample })
        val result = store.refresh(listOf("My Local Server"))
        assertTrue(result.isFailure)
        assertTrue(store.cache.value.entries.isEmpty())
    }

    @Test
    fun `staleness tracks fetch age and emptiness`() = runBlocking {
        val store = storeWith({ sample })
        assertTrue(store.isStale())
        store.refresh(listOf("DeepSeek"))
        assertFalse(store.isStale())
        now += ModelMetadataStore.STALE_AFTER_MS + 1
        assertTrue(store.isStale())
    }
}

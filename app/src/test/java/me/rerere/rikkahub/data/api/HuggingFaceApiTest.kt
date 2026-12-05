package me.rerere.rikkahub.data.api

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

/** F.7: the HuggingFace Hub calls run on plain OkHttp (Retrofit carried two calls only). */
class HuggingFaceApiTest {

    private val asked = mutableListOf<HttpUrl>()

    private fun hub(code: Int, body: String) = HuggingFaceAPI.create(
        OkHttpClient.Builder().addInterceptor { chain ->
            asked += chain.request().url
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("status")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build(),
    )

    @Test
    fun `a repo's gguf files are listed and the repo path keeps its slash`() = runBlocking<Unit> {
        val api = hub(200, """{"id":"Qwen/Q-GGUF","siblings":[{"rfilename":"q4.gguf","size":123},{"rfilename":"README.md","size":5}]}""")
        val result = HuggingFaceModelSearch.listGgufFiles(api, "Qwen/Q-GGUF")
        assertEquals(HuggingFaceModelSearch.FilesResult.Files(listOf(HuggingFaceModelSearch.GgufFileEntry("q4.gguf", 123))), result)
        assertEquals("/api/models/Qwen/Q-GGUF", asked.single().encodedPath)
        assertEquals("true", asked.single().queryParameter("blobs"))
    }

    @Test
    fun `a private or missing repo reads as needing access`() = runBlocking<Unit> {
        assertEquals(HuggingFaceModelSearch.FilesResult.RequiresAccess, HuggingFaceModelSearch.listGgufFiles(hub(401, "{}"), "a/b"))
        assertEquals(HuggingFaceModelSearch.FilesResult.Error("HTTP 500"), HuggingFaceModelSearch.listGgufFiles(hub(500, "{}"), "a/b"))
    }

    @Test
    fun `search sends the query and reads the rows`() = runBlocking<Unit> {
        val rows = HuggingFaceModelSearch.search(hub(200, """[{"id":"a/b","downloads":7}]"""), " llama ").getOrThrow()
        assertEquals(listOf("a/b"), rows.map { it.id })
        assertEquals("llama", asked.single().queryParameter("search"))
        assertEquals("gguf", asked.single().queryParameter("filter"))
    }
}

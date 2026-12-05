package me.rerere.rikkahub.data.api

import me.rerere.common.http.await
import me.rerere.rikkahub.data.model.HfModelDetail
import me.rerere.rikkahub.data.model.HfModelSearchResult
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * The public, unauthenticated HuggingFace Hub model API. No credentials are sent or accepted:
 * gated and private repos are surfaced through [HfModelDetail.gated] / [HfModelDetail.private]
 * on [getModel], never fetched with an access token.
 */
interface HuggingFaceAPI {
    suspend fun searchModels(search: String, filter: String, limit: Int): List<HfModelSearchResult>

    /** [repoId] is `<owner>/<name>`, e.g. "Qwen/Qwen3-4B-GGUF"; the `/` is a real path separator. */
    suspend fun getModel(repoId: String, blobs: Boolean): HfModelDetail

    companion object {
        private val HUB = "https://huggingface.co/".toHttpUrl()

        /** Plain OkHttp (Retrofit carried two calls only). */
        fun create(httpClient: OkHttpClient, hub: HttpUrl = HUB): HuggingFaceAPI = OkHttpHuggingFaceAPI(httpClient, hub)
    }
}

/** A HuggingFace answer that was not a success, with its HTTP status. */
class HuggingFaceHttpException(val code: Int) : Exception("HTTP $code")

private class OkHttpHuggingFaceAPI(private val client: OkHttpClient, private val hub: HttpUrl) : HuggingFaceAPI {

    override suspend fun searchModels(search: String, filter: String, limit: Int): List<HfModelSearchResult> =
        JsonInstant.decodeFromString(
            fetch(
                hub.newBuilder().addPathSegments("api/models")
                    .addQueryParameter("search", search)
                    .addQueryParameter("filter", filter)
                    .addQueryParameter("limit", limit.toString())
                    .build(),
            ),
        )

    override suspend fun getModel(repoId: String, blobs: Boolean): HfModelDetail =
        JsonInstant.decodeFromString(
            fetch(
                hub.newBuilder().addPathSegments("api/models").addPathSegments(repoId)
                    .addQueryParameter("blobs", blobs.toString())
                    .build(),
            ),
        )

    private suspend fun fetch(url: HttpUrl): String =
        client.newCall(Request.Builder().url(url).get().build()).await().use { response ->
            if (!response.isSuccessful) throw HuggingFaceHttpException(response.code)
            response.body.string()
        }
}

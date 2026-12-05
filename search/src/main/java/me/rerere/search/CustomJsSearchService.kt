package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.common.js.injectFetch
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.SearchService.Companion.json
import me.rerere.search.net.withEgressGuard

object CustomJsSearchService : SearchService<SearchServiceOptions.CustomJsOptions> {
    override val name: String = "Custom JS"

    @Composable
    override fun Description() {
        Text(stringResource(R.string.custom_js_desc))
    }

    override fun parameters(options: SearchServiceOptions.CustomJsOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "search keyword")
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.CustomJsOptions): InputSchema? {
        if (options.scrapeScript.isBlank()) return null
        return InputSchema.Obj(
            properties = buildJsonObject {
                put("urls", buildJsonObject {
                    put("type", "array")
                    put("description", "urls to scrape")
                    put("items", buildJsonObject {
                        put("type", "string")
                    })
                })
            },
            required = listOf("urls")
        )
    }

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.CustomJsOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val query = params["query"]?.jsonPrimitive?.content ?: error("query is required")
            val script = serviceOptions.searchScript.ifBlank { error("Search script is empty") }

            val resultJson = executeScript(
                userScript = script,
                invocation = "search(${quoteJsString(query)}, ${commonOptions.resultSize})"
            )

            json.decodeOrRetryable<SearchResult>(resultJson)
        }
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.CustomJsOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val script = serviceOptions.scrapeScript.ifBlank { error("Scrape script is empty") }
            val urlsJson = params["urls"]?.toString() ?: error("urls is required")

            val resultJson = executeScript(
                userScript = script,
                invocation = "scrape($urlsJson)"
            )

            json.decodeOrRetryable<ScrapedResult>(resultJson)
        }
    }

    private suspend fun executeScript(userScript: String, invocation: String): String {
        // Parity with eval_javascript: the native context is thread-affine
        // (create/use/destroy on one thread) and evaluate() blocks in native code, so the
        // whole lifecycle runs on a dedicated single-use daemon thread with memory/stack
        // budgets - a runaway script cannot OOM the process. Residual: the QuickJS binding
        // exposes no interrupt API, so a wall-clock kill of a spinning script is not
        // possible; the budget limits are the bound we can enforce.
        val done = CompletableDeferred<String>()
        Thread {
            var context: QuickJSContext? = null
            try {
                context = QuickJSContext.create()
                context.setMemoryLimit(64 * 1024 * 1024)
                context.setMaxStackSize(512 * 1024)
                // Egress-guarded client: the script's fetch() can reach arbitrary URLs the
                // model supplies (scrape_web, search results). Every other engine goes
                // through the same guard (Bing/DDG/SearXNG) — this was the one fetch path
                // without it, leaving loopback/LAN/metadata reachable from injected JS.
                context.injectFetch(httpClient.withEgressGuard())
                context.evaluate(userScript)

                val result = context.evaluate("JSON.stringify($invocation)")
                if (result is String) {
                    done.complete(result)
                } else {
                    done.completeExceptionally(IllegalStateException("Function returned null or undefined"))
                }
            } catch (t: Throwable) {
                done.completeExceptionally(t)
            } finally {
                runCatching { context?.destroy() }
            }
        }.apply {
            isDaemon = true
            name = "custom-js-search"
        }.start()
        return done.await()
    }

    private fun quoteJsString(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append("\"")
        return sb.toString()
    }

}

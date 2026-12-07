package me.rerere.search

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import me.rerere.search.net.SearchEngineCoolingDownException
import me.rerere.search.net.SearchEngineGate
import me.rerere.search.net.SearchEngineHealth
import kotlin.time.Clock

/**
 * One configured provider plus the callable that runs it. Production builds these via
 * [searchChainCandidates]; tests wrap lambdas. The wrapper keeps the chain free of
 * interface fakes and generic gymnastics.
 */
class SearchChainCandidate internal constructor(
    val options: SearchServiceOptions,
    val displayName: String,
    private val execute: suspend (JsonObject, SearchCommonOptions) -> Result<SearchResult>,
) {
    suspend fun search(params: JsonObject, commonOptions: SearchCommonOptions): Result<SearchResult> =
        execute(params, commonOptions)
}

/** Build the production candidate list. The resolve seam exists for tests. */
fun searchChainCandidates(
    services: List<SearchServiceOptions>,
    resolve: (SearchServiceOptions) -> SearchService<SearchServiceOptions> = { SearchService.getService(it) },
): List<SearchChainCandidate> = services.map { options ->
    SearchChainCandidate(options, options.displayName) { params, common ->
        resolve(options).search(params = params, commonOptions = common, serviceOptions = options)
    }
}

/** Result of a chain run: what answered, and what failed before it. */
data class SearchChainOutcome(
    val result: SearchResult,
    val answeredBy: String,
    /** The provider that answered: what research checks the recency filter against. */
    val answeredWith: SearchServiceOptions,
    /** "Name: reason" entries for providers that were tried and failed before the answer. */
    val failedAttempts: List<String>,
    /**
     * True when the cascade stopped because the caller's deadline
     * was reached rather than because every provider was tried. Callers (research) count
     * this as incomplete coverage, not as a thin topic.
     */
    val truncated: Boolean = false,
)

/** Per-candidate backstop; the search HTTP client's 30s callTimeout fires first. */
internal const val DEFAULT_SEARCH_CANDIDATE_TIMEOUT_MS = 45_000L

/**
 * Run a search across the configured providers: the selected primary first, then the rest
 * in configured list order. The next candidate is engaged ONLY for retryable failures
 * ([isRetryableSearchFailure]); non-retryable errors (400-class, misconfiguration) and
 * genuine empty answers stop the chain immediately - both are answers the user should see,
 * not invitations to keep shopping.
 *
 * Serve/put rules mirror the cache contract: a fresh cache entry short-circuits the
 * provider entirely; only non-empty successes are stored; [SearchResult.retrievedAt] is
 * stamped at fetch time so a cached serve reports the true data age.
 */
suspend fun runSearchChain(
    candidates: List<SearchChainCandidate>,
    primaryIndex: Int,
    params: JsonObject,
    commonOptions: SearchCommonOptions,
    cache: SearchResultCache? = null,
    perCandidateTimeoutMs: Long = DEFAULT_SEARCH_CANDIDATE_TIMEOUT_MS,
    /**
     * Research asks for an empty cross-check: a genuinely empty answer is
     * still an answer for interactive search (the user sees it), but for research an empty
     * primary usually means one engine had a bad day. With this flag an empty primary gets
     * ONE alternate engine tried before the empty answer is accepted; the first empty is
     * kept as the fallback result and stands whenever no alternate confirms or beats it
     * (the alternate is empty too, fails, is missing, or the deadline runs out). An engine
     * that honestly found nothing is never reported as "all providers failed".
     */
    crossCheckEmptyPrimary: Boolean = false,
    /**
     * Absolute wall-clock deadline for the WHOLE cascade. Research
     * scales it by the provider count so a slow/hung primary cannot starve the fallbacks;
     * when the deadline wins the chain reports a truncated cascade instead of presenting a
     * partial attempt as a thin topic.
     */
    deadlineMs: Long? = null,
): Result<SearchChainOutcome> {
    if (candidates.isEmpty()) {
        return Result.failure(IllegalStateException("No search providers are configured"))
    }
    // resultSize is user-typed: a negative value used to throw inside every
    // engine's take() (classified fatal -> every search failed) and 0 read as an anti-bot
    // empty. Clamp once here, in front of both the cache key and the engines.
    val safeCommon = commonOptions.copy(
        resultSize = commonOptions.resultSize.coerceIn(
            SearchCommonOptions.RESULT_SIZE_MIN,
            SearchCommonOptions.RESULT_SIZE_MAX,
        ),
    )
    val primary = primaryIndex.coerceIn(0, candidates.lastIndex)
    val ordered = buildList {
        add(candidates[primary])
        candidates.forEachIndexed { index, candidate -> if (index != primary) add(candidate) }
    }

    val failed = mutableListOf<String>()
    var firstEmptyOutcome: SearchChainOutcome? = null
    var emptyCrossChecked = false
    var truncated = false
    for (candidate in ordered) {
        // A cascade must stop at the caller's deadline, and say
        // so: the remaining providers are recorded as "not tried" and the failure is a
        // timeout (truncated), not an honest "all providers failed".
        if (deadlineMs != null) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0) {
                truncated = true
                failed += "${candidate.displayName}: not tried (search deadline reached)"
                break
            }
        }
        val cacheKey = cache?.let {
            SearchResultCache.cacheKeyFor(
                candidate.options.id,
                safeCommon.resultSize,
                params,
                optionsFingerprint = candidate.options.hashCode(),
            )
        }
        if (cacheKey != null) {
            cache.get(cacheKey)?.let { cached ->
                return Result.success(
                    SearchChainOutcome(cached, candidate.displayName, candidate.options, failed.toList(), truncated),
                )
            }
        }

        // Every attempt funnels through the per-engine gate: max
        // 2 in-flight per engine (research fires its sub-queries in parallel) and a shared
        // cooldown after retryable failures. A cooling engine fails fast so the chain moves
        // to the next provider instead of joining the challenge storm.
        val engineId = candidate.options.id.toString()
        val remainingBudgetMs = deadlineMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(1) }
        val candidateTimeoutMs = remainingBudgetMs
            ?.let { minOf(perCandidateTimeoutMs, it) }
            ?: perCandidateTimeoutMs
        val outcome = withTimeoutOrNull(candidateTimeoutMs.coerceAtLeast(1)) {
            SearchEngineGate.run(engineId) { candidate.search(params, safeCommon) }
        } ?: Result.failure(
            SearchTimedOutException("${candidate.displayName} timed out after $candidateTimeoutMs ms")
        )
        val answer = outcome.getOrNull()
        if (answer != null) {
            SearchEngineGate.recordSuccess(engineId)
            SearchEngineHealth.recordSuccess(candidate.options.id.toString())
            val stamped = answer.copy(retrievedAt = Clock.System.now().toString())
            // Answer-only results (items empty, answer set) are
            // real answers: cache them too, so a repeated query is not re-billed.
            if (cacheKey != null && (stamped.items.isNotEmpty() || !stamped.answer.isNullOrBlank())) {
                cache.put(cacheKey, stamped)
            }
            val chainOutcome = SearchChainOutcome(stamped, candidate.displayName, candidate.options, failed.toList())
            // Empty cross-check (research only, see the KDoc above).
            if (crossCheckEmptyPrimary && stamped.items.isEmpty() && stamped.answer.isNullOrBlank()) {
                if (emptyCrossChecked) {
                    return Result.success(firstEmptyOutcome ?: chainOutcome)
                }
                firstEmptyOutcome = chainOutcome
                emptyCrossChecked = true
                failed += "${candidate.displayName}: empty (cross-checked)"
                continue
            }
            return Result.success(chainOutcome)
        }

        val error = outcome.exceptionOrNull() ?: RuntimeException("Search failed without an exception")
        // The gate refused without calling the engine. Booking that as a failure doubled the
        // cooldown on every refusal and pushed a once-failed engine to FAILING.
        if (error is SearchEngineCoolingDownException || error is SearchBreakerOpenException) {
            failed += "${candidate.displayName}: ${shortSearchFailureReason(error)}"
            continue
        }
        SearchEngineHealth.recordFailure(candidate.options.id.toString(), shortSearchFailureReason(error))
        if (isRetryableSearchFailure(error)) {
            SearchEngineGate.recordFailure(engineId)
        }
        if (!isRetryableSearchFailure(error)) {
            // A cross-check alternate's own misconfiguration does not cancel the empty answer
            // the primary already gave.
            firstEmptyOutcome?.let { return Result.success(it) }
            return Result.failure(error)
        }
        failed += "${candidate.displayName}: ${shortSearchFailureReason(error)}"
    }

    // The last candidate can consume the remaining deadline, so a
    // deadline-expired loop exit is truncated even without a "not tried" entry.
    if (deadlineMs != null && System.currentTimeMillis() >= deadlineMs) {
        truncated = true
    }
    // The cross-checked empty answer was not beaten by any alternate: it is the answer.
    // A deadline that cut the cross-check short still marks the outcome as truncated.
    firstEmptyOutcome?.let { return Result.success(it.copy(truncated = truncated)) }
    return if (truncated) {
        Result.failure(
            SearchTimedOutException(
                "search cascade truncated at the deadline after ${failed.size} attempt(s): " +
                    failed.joinToString("; "),
            )
        )
    } else {
        Result.failure(
            SearchRetryableException("All search providers failed: ${failed.joinToString("; ")}")
        )
    }
}

/** True when a failed search attempt may be retried on another provider. */
internal fun isRetryableSearchFailure(error: Throwable): Boolean =
    error is SearchRetryableException || error is java.io.IOException

/** Short human-readable reason used in the model-facing attempt list. */
internal fun shortSearchFailureReason(error: Throwable): String = when {
    error is SearchRateLimitedException -> "rate-limited"
    error is SearchTimedOutException -> "timed out"
    error is SearchRetryableException -> "unavailable"
    error is java.io.IOException -> "network error"
    else -> error.javaClass.simpleName
}

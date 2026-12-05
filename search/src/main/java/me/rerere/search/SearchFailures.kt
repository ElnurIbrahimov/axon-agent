package me.rerere.search

import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.Json

/**
 * Base for search failures that the fallback chain may retry against another configured
 * provider: the engine was unreachable, rate-limited, blocked, or refused for
 * server-side reasons - a different provider may still answer.
 *
 * Deliberately NOT retryable: bad requests (400/422). A client-side failure fails the
 * same way on the next provider too; the chain must stop instead of shopping for one that
 * accepts the same broken input. 404 IS retryable: a missing
 * endpoint or a misconfigured provider URL says nothing about the next candidate, which may
 * still answer. Per-provider credentials are NOT shared, though: an auth,
 * quota or anti-bot problem on one provider says nothing about the next, so 401/402/403 and
 * transient statuses stay retryable.
 */
open class SearchRetryableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * A provider exceeded the fallback chain's per-candidate deadline and was
 * abandoned; retryable like any other provider-side unavailability.
 */
class SearchTimedOutException(message: String) : SearchRetryableException(message)

/**
 * HTTP statuses a different configured provider may answer where this one
 * failed: provider-specific auth/quota (401/402/403), missing endpoints (404),
 * transient conditions (408/409/423/425/429) and provider outages (5xx).
 * In a multi-provider chain each provider has its own credentials and its own edge, so a
 * failure here says nothing about the next candidate. Client errors (400/422) stay fatal -
 * the same request fails the same way everywhere.
 */
internal fun isRetryableSearchStatus(status: Int): Boolean = when (status) {
    401, 402, 403, 404, 408, 409, 423, 425, 429 -> true
    else -> status in 500..599
}

/**
 * The retryable failure for a failed search/read HTTP response, or null
 * when the status is a deterministic client error (400/422) the fallback chain must stop on.
 */
internal fun retryableSearchFailureOrNull(status: Int, message: String? = null): Throwable? =
    if (isRetryableSearchStatus(status)) {
        SearchRetryableException(message ?: "response failed #$status")
    } else {
        null
    }

/**
 * Throw the correctly-classified failure for a failed search HTTP response:
 * retryable statuses cascade to the next configured provider; everything else keeps the
 * engine's original fatal semantics and message.
 *
 * Takes the Response itself and closes it before throwing: the await-based
 * engines threw on a non-success status without ever reading the body, leaving the
 * connection checked out on every failed attempt (the sibling execute()-based sites were
 * already `.use{}`-wrapped).
 */
internal fun searchResponseFailed(response: okhttp3.Response, message: String): Nothing {
    runCatching { response.close() }
    throw retryableSearchFailureOrNull(response.code, message) ?: IllegalStateException(message)
}

/**
 * Status-only entry point for callers/tests without a live Response:
 * classification is identical, nothing to close.
 */
internal fun searchResponseFailed(status: Int, message: String): Nothing {
    throw retryableSearchFailureOrNull(status, message) ?: IllegalStateException(message)
}

/** What a log line or error message may show of a response body: its length and first 200 characters. */
internal fun bodyPreview(body: String): String = "${body.length} chars: ${body.take(200)}"

/**
 * Decode a provider response body so malformed JSON degrades to
 * a retryable failure instead of stopping the whole fallback chain. Raw Json.decodeFromString
 * throws SerializationException, which isRetryableSearchFailure does not classify as
 * retryable, so one drifting provider used to kill every candidate behind it via
 * SearchChain's fatal-stop path. This is now the single decode entry point for engine bodies
 * (SearchDecodeRetryableTest ratchets that).
 */
internal inline fun <reified T> Json.decodeOrRetryable(body: String): T =
    try {
        decodeFromString<T>(body)
    } catch (error: SerializationException) {
        throw SearchRetryableException("response body could not be decoded", error)
    }

/**
 * Parse a provider body into a JsonElement, degrading malformed/challenge
 * pages to a retryable failure (same rationale as [decodeOrRetryable]): Firecrawl's
 * parseToJsonElement path bypassed the decode helper and re-introduced the chain-kill.
 */
internal fun Json.parseToJsonElementOrRetryable(body: String): kotlinx.serialization.json.JsonElement =
    try {
        parseToJsonElement(body)
    } catch (error: SerializationException) {
        throw SearchRetryableException("response body could not be parsed", error)
    }

/**
 * Serialize-decode variant of [decodeOrRetryable]: decoding a
 * JsonElement (Firecrawl's nested data object) used the raw API, so its
 * SerializationException still killed the whole fallback chain.
 */
internal inline fun <reified T> Json.decodeFromJsonElementOrRetryable(
    element: kotlinx.serialization.json.JsonElement,
): T =
    try {
        decodeFromJsonElement<T>(element)
    } catch (error: SerializationException) {
        throw SearchRetryableException("response element could not be decoded", error)
    }

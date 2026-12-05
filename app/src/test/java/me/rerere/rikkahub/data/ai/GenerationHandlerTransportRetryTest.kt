package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationHandlerTransportRetryTest {
    @Test
    fun `does not report an empty stream after meaningful output`() {
        assertFalse(shouldReportEmptyGenerationStream(receivedMeaningfulOutput = true))
    }

    @Test
    fun `reports an empty stream when no meaningful output arrived (Finish-only clean close)`() {
        // Ten-lens 2026-10-13 (L02-04) - every transport synthesizes a Finish chunk on a
        // clean close; bookkeeping-only streams must still be retried like transport failures.
        assertTrue(shouldReportEmptyGenerationStream(receivedMeaningfulOutput = false))
    }

    @Test
    fun `retries an abort before any model output`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = IOException("Software caused connection abort"),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not replay a stream after meaningful output`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = IOException("connection reset"),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = true,
            )
        )
    }

    @Test
    fun `a rejected key retries when another key is configured`() {
        // deep-10 D3-H2 - the failed key is parked; streamText re-reads keyRoulette.next()
        // on resubscription, so one re-dispatch rotates inside the same turn.
        for (status in listOf(401, 402, 403)) {
            assertTrue(
                "status $status with a second key must rotate",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("auth", status),
                    retryAttempt = 0,
                    maxRetries = 2,
                    receivedMeaningfulOutput = false,
                    alternativeCredentialAvailable = true,
                ),
            )
        }
    }

    @Test
    fun `a rejected key stays terminal on a single-key provider`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("auth", 401),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
                alternativeCredentialAvailable = false,
            ),
        )
    }

    @Test
    fun `a bad request does not rotate keys`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("bad request", 400),
                retryAttempt = 0,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
                alternativeCredentialAvailable = true,
            ),
        )
    }

    @Test
    fun `does not retry after the configured attempts`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = IOException("connection reset"),
                retryAttempt = 2,
                maxRetries = 2,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `retries non network failures`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = IllegalStateException("response body could not be decoded"),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry user cancellation`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = CancellationException("Generation cancelled by user"),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a provider business error`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = ResponseStreamErrorException(
                    code = "context_length_exceeded",
                    message = "Response API response.failed [context_length_exceeded]: maximum context length",
                ),
                retryAttempt = 0,
                maxRetries = 10,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry deterministic 4xx client errors`() {
        for (statusCode in listOf(400, 401, 403, 404)) {
            assertFalse(
                "status $statusCode should not retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("client error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries the 4xx statuses that signal a transient condition`() {
        for (statusCode in listOf(408, 409, 425, 429)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("transient client error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries 5xx server errors`() {
        for (statusCode in listOf(500, 503)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryGenerationStreamFailure(
                    failure = HttpException("server error", statusCode = statusCode),
                    retryAttempt = 0,
                    maxRetries = 5,
                    receivedMeaningfulOutput = false,
                )
            )
        }
    }

    @Test
    fun `retries a failure with no status code attached`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("no status known", statusCode = null),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `a wrapped deterministic 4xx is still found through the cause chain`() {
        val wrapped = RuntimeException(
            "wrapper",
            HttpException("client error", statusCode = 400),
        )
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = wrapped,
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a 429 resource exhausted quota error`() {
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = HttpException(
                    "RESOURCE_EXHAUSTED: Quota exceeded",
                    statusCode = 429,
                ),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a 429 whose cause chain reports resource has been exhausted`() {
        val wrapped = RuntimeException(
            "wrapper",
            HttpException("The resource has been exhausted", statusCode = 429),
        )
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = wrapped,
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `still retries a plain 429 rate limit message`() {
        assertTrue(
            shouldRetryGenerationStreamFailure(
                failure = HttpException("Rate limit exceeded, please slow down", statusCode = 429),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `a deterministic 4xx still yields to max-retries and cancellation precedence`() {
        assertFalse(
            "receivedMeaningfulOutput still wins",
            shouldRetryGenerationStreamFailure(
                failure = HttpException("client error", statusCode = 429),
                retryAttempt = 0,
                maxRetries = 5,
                receivedMeaningfulOutput = true,
            )
        )
        assertFalse(
            "max retries still wins",
            shouldRetryGenerationStreamFailure(
                failure = HttpException("client error", statusCode = 429),
                retryAttempt = 5,
                maxRetries = 5,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `does not retry a prompt block in place`() {
        // deep-10 02 - the provider refused the prompt itself (promptFeedback.blockReason):
        // replaying the same request only repeats the refusal.
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = PromptBlockedException("SAFETY"),
                retryAttempt = 0,
                maxRetries = 10,
                receivedMeaningfulOutput = false,
            )
        )
    }

    @Test
    fun `a provider that already ran its own retry ladder is not retried again, and can still fail over`() {
        // Gemini OAuth tries every endpoint with backoff before it gives up; the loop's own
        // retries used to run that whole ladder again, several times over.
        val exhausted = ProviderRetriesExhaustedException("overloaded", HttpException("overloaded", 503))
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = exhausted,
                retryAttempt = 0,
                maxRetries = 3,
                receivedMeaningfulOutput = false,
            )
        )
        // Stack-trace recovery may hand the loop a copy that wraps the original.
        assertFalse(
            shouldRetryGenerationStreamFailure(
                failure = IOException("copy", exhausted),
                retryAttempt = 0,
                maxRetries = 3,
                receivedMeaningfulOutput = false,
            )
        )
        assertEquals("server error 503", failoverReasonFor(exhausted))
    }
}

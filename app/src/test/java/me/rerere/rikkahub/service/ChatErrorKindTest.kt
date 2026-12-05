package me.rerere.rikkahub.service

import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/** Every failure lands in the kind its plain sentence and buttons are chosen by. */
class ChatErrorKindTest {

    @Test
    fun `failures map to their kind`() {
        val cases = listOf(
            HttpException("bad key", 401) to ChatErrorKind.AUTH,
            HttpException("forbidden", 403) to ChatErrorKind.AUTH,
            HttpException("pay up", 402) to ChatErrorKind.PAYMENT,
            HttpException("slow down", 429) to ChatErrorKind.RATE_LIMIT,
            HttpException("overloaded", 503) to ChatErrorKind.SERVER,
            HttpException("request timeout", 408) to ChatErrorKind.TIMEOUT,
            SocketTimeoutException("read timed out") to ChatErrorKind.TIMEOUT,
            IOException("Unable to resolve host") to ChatErrorKind.NETWORK,
            IllegalStateException("This model's maximum context length is 128000 tokens") to ChatErrorKind.CONTEXT_LIMIT,
            IllegalStateException("something else") to ChatErrorKind.OTHER,
        )
        cases.forEach { (error, kind) -> assertEquals(error.message, kind, classifyChatError(error)) }
    }
}

package me.rerere.common.http

import okhttp3.ResponseBody

/**
 * The whole body when it is at most [maxBytes], else null; closes the body, as [ResponseBody.bytes]
 * does. Reads at most [maxBytes] + 1 bytes, so a body that does not declare its length (or lies
 * about it) cannot fill memory first.
 */
fun ResponseBody.bytesWithin(maxBytes: Long): ByteArray? = use {
    val source = source()
    if (source.request(maxBytes + 1)) return null
    source.buffer.readByteArray()
}

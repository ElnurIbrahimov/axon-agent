package me.rerere.ai.util

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * Loopback, any-local, link-local (incl. the cloud metadata address), private (incl. 100.64/10
 * and fc00::/7) or multicast. The same rule as the app's egress guard (GuardedDns), which this
 * module cannot depend on.
 */
internal fun InetAddress.isPrivateTarget(): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress) {
        return true
    }
    if (this is Inet4Address) {
        val first = address[0].toInt() and 0xFF
        val second = address[1].toInt() and 0xFF
        if (first == 100 && second in 64..127) return true
    }
    if (this is Inet6Address && (address[0].toInt() and 0xFE) == 0xFC) return true
    return false
}

private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

/** The address [host] names when it is an IP literal (no lookup happens), else null. */
private fun literalAddress(host: String): InetAddress? =
    if (IPV4_LITERAL.matches(host) || host.contains(':')) runCatching { InetAddress.getByName(host) }.getOrNull() else null

/** True when [host] is a private IP literal other than [allowedHost]. */
internal fun isPrivateLiteral(host: String, allowedHost: String?): Boolean =
    !host.equals(allowedHost, ignoreCase = true) && literalAddress(host)?.isPrivateTarget() == true

/**
 * A client for a URL a provider's response named: it reaches [allowedHost] (the provider's own
 * host) and otherwise only public addresses. Names are checked when they resolve, on every
 * redirect hop; OkHttp connects to IP literals without a lookup, so those are checked before the
 * request is sent (callers should also check the first URL with [isPrivateLiteral], so that no
 * connection is opened at all).
 */
internal fun OkHttpClient.publicOrHost(allowedHost: String?): OkHttpClient =
    newBuilder()
        .dns { host ->
            val addresses = Dns.SYSTEM.lookup(host)
            if (!host.equals(allowedHost, ignoreCase = true) && addresses.any { it.isPrivateTarget() }) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            addresses
        }
        .addNetworkInterceptor { chain ->
            val host = chain.request().url.host
            if (isPrivateLiteral(host, allowedHost)) throw UnknownHostException("blocked_private_address: $host")
            chain.proceed(chain.request())
        }
        .build()

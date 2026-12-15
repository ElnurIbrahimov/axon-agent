package me.rerere.ai.util

import me.rerere.common.net.GuardedDns
import me.rerere.common.net.PrivateAddressPolicy
import me.rerere.common.net.hostIsBlockedLiteral
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * `:ai`'s layer on the shared private-address guard (E8, `me.rerere.common.net`): a URL a
 * provider's response named may reach the provider's own host ([allowedHost]), private or not,
 * and otherwise only public addresses.
 */
private class ProviderHostPolicy(private val allowedHost: String?) : PrivateAddressPolicy {
    override fun allowsPrivate(host: String, address: InetAddress?): Boolean = host.equals(allowedHost, ignoreCase = true)
}

/** True when [host] is a private IP literal other than [allowedHost]. */
internal fun isPrivateLiteral(host: String, allowedHost: String?): Boolean =
    hostIsBlockedLiteral(host, ProviderHostPolicy(allowedHost))

/**
 * A client for a URL a provider's response named: it reaches [allowedHost] (the provider's own
 * host) and otherwise only public addresses. Names are checked when they resolve, on every
 * redirect hop; OkHttp connects to IP literals without a lookup, so those are checked before the
 * request is sent (callers should also check the first URL with [isPrivateLiteral], so that no
 * connection is opened at all).
 */
internal fun OkHttpClient.publicOrHost(allowedHost: String?): OkHttpClient {
    val policy = ProviderHostPolicy(allowedHost)
    return newBuilder()
        .dns(GuardedDns(Dns.SYSTEM, policy))
        .addNetworkInterceptor { chain ->
            val host = chain.request().url.host
            if (hostIsBlockedLiteral(host, policy)) throw UnknownHostException("blocked_private_address: $host")
            chain.proceed(chain.request())
        }
        .build()
}

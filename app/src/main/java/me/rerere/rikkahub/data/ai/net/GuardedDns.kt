package me.rerere.rikkahub.data.ai.net

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * True when this address must never be a tool-driven HTTP target: loopback, link-local,
 * site-local (RFC1918), any-local, multicast, CGNAT (100.64.0.0/10), or IPv6 unique-local
 * (fc00::/7).
 *
 * 169.254.169.254, the cloud metadata address, falls out of the link-local check.
 */
internal fun InetAddress.isBlockedTarget(): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress
    ) {
        return true
    }
    // 100.64.0.0/10 is not covered by isSiteLocalAddress.
    if (this is Inet4Address) {
        val b = address
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        if (first == 100 && second in 64..127) return true
    }
    // fc00::/7 (unique-local) is not covered by isSiteLocalAddress, which only matches
    // the deprecated fec0::/10 for Inet6Address.
    if (this is Inet6Address) {
        val first = address[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true
    }
    return false
}

/**
 * An OkHttp [Dns] that refuses to resolve a hostname to any private or otherwise
 * non-routable address.
 *
 * Guarding here rather than by inspecting the URL string is deliberate: OkHttp resolves
 * every redirect hop through this same [Dns], so a public URL that 302s to
 * `http://127.0.0.1:8080` is blocked without any extra redirect-tracking logic.
 *
 * The entire answer set is rejected if any address in it is unsafe: accepting the safe
 * subset would let a hostile resolver smuggle a private address alongside a public one.
 *
 * A private answer passes only where [policy] allows it for this name (his listed servers, see
 * [EgressPolicy.myServers]); the Boolean constructor is a constant policy.
 */
class GuardedDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val policy: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
) : Dns {

    constructor(delegate: Dns, allowPrivate: Boolean) : this(delegate, EgressPolicy.of(allowPrivate))

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        val blocked = addresses.firstOrNull { it.isBlockedTarget() && !policy.allowsPrivate(hostname, it) }
        if (blocked != null) {
            throw UnknownHostException(
                "blocked_private_address: $hostname resolves to ${blocked.hostAddress}",
            )
        }
        return addresses
    }
}

private val IPV4_LITERAL_RE = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

/** An IPv4 dotted-quad, or an IPv6 literal (bracket-free, so it contains ':'). */
internal fun isIpLiteral(host: String): Boolean = IPV4_LITERAL_RE.matches(host) || host.contains(':')

/**
 * True when [host] is an IP literal that [isBlockedTarget] refuses. OkHttp routes a
 * literal-IP host straight to the socket without consulting the custom [Dns] (its route
 * selector short-circuits `canParseAsIpAddress`), so [GuardedDns] never sees it; a caller
 * uses this to reject such a host before dialing.
 *
 * A host counts as a literal when it is an IPv4 dotted-quad or contains ':' (an OkHttp
 * `HttpUrl.host` for IPv6 is bracket-free, and a real hostname never contains ':'). Only
 * literals are inspected, so no DNS query happens here; a hostname returns false. A literal
 * that fails to parse is refused (fail closed) rather than throwing. A private literal [policy]
 * allows (one of his listed servers) is not blocked.
 */
internal fun hostIsBlockedLiteral(host: String, policy: EgressPolicy = EgressPolicy.PUBLIC_ONLY): Boolean {
    if (!isIpLiteral(host)) return false
    return try {
        // No DNS lookup happens for an IP literal; getByName just parses it.
        val address = InetAddress.getByName(host)
        address.isBlockedTarget() && !policy.allowsPrivate(host, address)
    } catch (e: UnknownHostException) {
        true
    }
}

/**
 * Wrap [this] client so tool-driven requests cannot reach a private target by either name or
 * literal. The [GuardedDns] wrapper covers hostname resolution on every hop; the network
 * interceptor covers literal-IP hosts, which OkHttp routes without consulting [Dns]. A
 * caller-side [hostIsBlockedLiteral] pre-check on the initial URL makes that case
 * deterministic, while this interceptor still guards literal-IP redirect hops.
 *
 * Also sets a 30 s [OkHttpClient.Builder.callTimeout] bounding the entire call, including
 * trickling reads: a coroutine `withTimeoutOrNull` around a blocking `execute()` has no
 * suspension point to interrupt, so it cannot enforce a caller-side timeout on its own.
 */
internal fun OkHttpClient.withEgressGuard(
    allowPrivate: Boolean = false,
    /** Bounds the whole call; a caller with a shorter budget (search_web, research reads) passes it. */
    callTimeoutMs: Long = 30_000L,
): OkHttpClient = withEgressGuard(EgressPolicy.of(allowPrivate), callTimeoutMs)

/**
 * The same guard with the private addresses [policy] allows (web_fetch passes his listed servers,
 * bound to the call's first host with [EgressPolicy.startingAt]). Every hop, redirects included, is
 * checked against it: names in [GuardedDns], literal IPs and proxied hops in the interceptor.
 */
internal fun OkHttpClient.withEgressGuard(
    policy: EgressPolicy,
    callTimeoutMs: Long = 30_000L,
): OkHttpClient =
    newBuilder()
        .dns(GuardedDns(Dns.SYSTEM, policy))
        // A shorter limit the caller already set (search_web's 8 s page reads) is kept; this used
        // to reset every guarded client to 30 s.
        .callTimeout(effectiveCallTimeoutMs(callTimeoutMillis.toLong(), callTimeoutMs), TimeUnit.MILLISECONDS)
        .addNetworkInterceptor { chain ->
            val host = chain.request().url.host
            val route = chain.connection()?.route()
            checkEgressHop(host, route?.proxy?.type(), route?.socketAddress?.address, policy)
            // The hop goes: a chain that left his listed servers may not come back to them.
            policy.recordHop(host)
            chain.proceed(chain.request())
        }
        .build()

/**
 * The interceptor's check of one hop to [host] over a route through [proxy] to [address] (the
 * resolved address on a direct route). Throws `blocked_private_address` when [policy] refuses it:
 * - a private literal it does not allow (OkHttp routes literals without asking [GuardedDns]);
 * - through an HTTP or SOCKS proxy the PROXY resolves the target, so GuardedDns never saw the name:
 *   [checkProxiedHost];
 * - on a direct route, a private address the policy does not allow for this host now: the
 *   connection may be one an earlier hop of the same call opened, reused without a new lookup
 *   (a chain that went nas.lan, a public page, then nas.lan again).
 */
internal fun checkEgressHop(host: String, proxy: Proxy.Type?, address: InetAddress?, policy: EgressPolicy) {
    if (hostIsBlockedLiteral(host, policy)) throw UnknownHostException("blocked_private_address: $host")
    if (proxy != null && proxy != Proxy.Type.DIRECT) {
        if (policy !== EgressPolicy.ALLOW_PRIVATE) checkProxiedHost(host, policy = policy)
        return
    }
    if (address != null && address.isBlockedTarget() && !policy.allowsPrivate(host, address)) {
        throw UnknownHostException("blocked_private_address: $host resolves to ${address.hostAddress}")
    }
}

internal fun effectiveCallTimeoutMs(existingMs: Long, requestedMs: Long): Long =
    if (existingMs in 1 until requestedMs) existingMs else requestedMs

private val LAN_NAME_SUFFIXES =listOf(".local", ".lan", ".home", ".internal", ".localdomain", ".home.arpa", ".localhost")

/**
 * A name only the local network answers: a single label, `localhost`, or a LAN-only suffix. Not
 * for IP literals. [checkProxiedHost] refuses it on a proxied hop and the in-app proxy sends it
 * direct (`bypassesProxy`), from this one list so the two cannot drift apart.
 */
internal fun isLanName(host: String): Boolean {
    val name = host.lowercase().trimEnd('.')
    return '.' !in name || name == "localhost" || LAN_NAME_SUFFIXES.any { name.endsWith(it) }
}

/**
 * The check [GuardedDns] would have made, for a host a proxy is about to resolve. A single-label
 * name, `localhost`, or a LAN-only suffix is refused outright; any other name is resolved on the
 * phone and refused when it points at a private address. A name the phone cannot resolve at all
 * is left to the proxy (that is often why a proxy is configured), so this narrows rather than
 * closes the gap for a proxy that sits inside a LAN. A host [policy] allows (one of his listed
 * servers) passes.
 */
internal fun checkProxiedHost(host: String, dns: Dns = Dns.SYSTEM, policy: EgressPolicy = EgressPolicy.PUBLIC_ONLY) {
    if (hostIsBlockedLiteral(host, policy)) throw UnknownHostException("blocked_private_address: $host")
    val name = host.lowercase().trimEnd('.')
    if (isIpLiteral(name)) return
    if (isLanName(name)) {
        if (policy.allowsPrivate(name, null)) return
        throw UnknownHostException("blocked_private_address: $host")
    }
    val addresses = try {
        dns.lookup(name)
    } catch (e: UnknownHostException) {
        return
    }
    val blocked = addresses.firstOrNull { it.isBlockedTarget() && !policy.allowsPrivate(name, it) }
    if (blocked != null) {
        throw UnknownHostException("blocked_private_address: $host resolves to ${blocked.hostAddress}")
    }
}

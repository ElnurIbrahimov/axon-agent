package me.rerere.common.net

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

// E8: the one private-address (SSRF) guard. `:ai`, `:search` and `:app` each had a copy of it, so
// the next fix (a redirect, DNS rebinding, a new range) would have landed in one copy only. Each
// module layers its own policy on top: the app's My servers (its EgressPolicy extends
// PrivateAddressPolicy) and MCP endpoint rules, `:ai`'s provider host.

/**
 * Which private addresses (the ones [isBlockedTarget] refuses) a request may reach. [GuardedDns]
 * asks it for every name a hop resolves, [withEgressGuard] for every literal IP and proxied hop.
 */
interface PrivateAddressPolicy {
    /**
     * May a hop to [host], as the URL writes it, reach [address], a private one? [address] is null
     * for a name a proxy resolves (the phone never saw its address).
     */
    fun allowsPrivate(host: String, address: InetAddress?): Boolean

    /** A hop of this chain to [host] passed the checks and is about to be sent ([withEgressGuard]'s interceptor). */
    fun recordHop(host: String) {}

    /** True for a policy that allows every private address: a proxied hop is then not checked at all. */
    val allowsAnyPrivate: Boolean get() = false

    companion object {
        /** Public addresses only. */
        val PUBLIC_ONLY: PrivateAddressPolicy = Constant(false)

        /** Any address (a server he configured himself, like his SearXNG). */
        val ALLOW_PRIVATE: PrivateAddressPolicy = Constant(true)

        fun of(allowPrivate: Boolean): PrivateAddressPolicy = if (allowPrivate) ALLOW_PRIVATE else PUBLIC_ONLY
    }

    private class Constant(private val allow: Boolean) : PrivateAddressPolicy {
        override fun allowsPrivate(host: String, address: InetAddress?) = allow
        override val allowsAnyPrivate: Boolean get() = allow
    }
}

/**
 * True when this address must never be a tool-driven HTTP target: loopback, link-local,
 * site-local (RFC1918), any-local, multicast, CGNAT (100.64.0.0/10), or IPv6 unique-local
 * (fc00::/7).
 *
 * 169.254.169.254, the cloud metadata address, falls out of the link-local check.
 */
fun InetAddress.isBlockedTarget(): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress
    ) {
        return true
    }
    // 100.64.0.0/10 is not covered by isSiteLocalAddress.
    if (this is Inet4Address) {
        val first = address[0].toInt() and 0xFF
        val second = address[1].toInt() and 0xFF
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
 * A private answer passes only where [policy] allows it for this name; the Boolean constructor
 * is a constant policy.
 */
class GuardedDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val policy: PrivateAddressPolicy = PrivateAddressPolicy.PUBLIC_ONLY,
) : Dns {

    constructor(delegate: Dns, allowPrivate: Boolean) : this(delegate, PrivateAddressPolicy.of(allowPrivate))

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
fun isIpLiteral(host: String): Boolean = IPV4_LITERAL_RE.matches(host) || host.contains(':')

/**
 * True when [host] is an IP literal that [isBlockedTarget] refuses. OkHttp routes a
 * literal-IP host straight to the socket without consulting the custom [Dns] (its route
 * selector short-circuits `canParseAsIpAddress`), so [GuardedDns] never sees it; a caller
 * uses this to reject such a host before dialing.
 *
 * A host counts as a literal when it is an IPv4 dotted-quad or contains ':' (an OkHttp
 * `HttpUrl.host` for IPv6 is bracket-free, and a real hostname never contains ':'). Only
 * literals are inspected, so no DNS query happens here; a hostname, a null or a blank host
 * returns false. A literal that fails to parse is refused (fail closed) rather than throwing.
 * A private literal [policy] allows is not blocked.
 */
fun hostIsBlockedLiteral(host: String?, policy: PrivateAddressPolicy = PrivateAddressPolicy.PUBLIC_ONLY): Boolean {
    if (host.isNullOrBlank() || !isIpLiteral(host)) return false
    return try {
        // No DNS lookup happens for an IP literal; getByName just parses it.
        val address = InetAddress.getByName(host)
        address.isBlockedTarget() && !policy.allowsPrivate(host, address)
    } catch (e: UnknownHostException) {
        true
    }
}

/**
 * Wrap [this] client so requests cannot reach a private target by either name or literal. The
 * [GuardedDns] wrapper covers hostname resolution on every hop; the network interceptor covers
 * literal-IP hosts, which OkHttp routes without consulting [Dns]. A caller-side
 * [hostIsBlockedLiteral] pre-check on the initial URL makes that case deterministic, while this
 * interceptor still guards literal-IP redirect hops.
 *
 * Also sets a [OkHttpClient.Builder.callTimeout] (30 s unless asked otherwise) bounding the entire
 * call, including trickling reads: a coroutine `withTimeoutOrNull` around a blocking `execute()`
 * has no suspension point to interrupt, so it cannot enforce a caller-side timeout on its own.
 */
fun OkHttpClient.withEgressGuard(
    allowPrivate: Boolean = false,
    /** Bounds the whole call; a caller with a shorter budget (search_web, research reads) passes it. */
    callTimeoutMs: Long = 30_000L,
): OkHttpClient = withEgressGuard(PrivateAddressPolicy.of(allowPrivate), callTimeoutMs)

/**
 * The same guard with the private addresses [policy] allows. Every hop, redirects included, is
 * checked against it: names in [GuardedDns], literal IPs and proxied hops in the interceptor.
 */
fun OkHttpClient.withEgressGuard(
    policy: PrivateAddressPolicy,
    callTimeoutMs: Long = 30_000L,
): OkHttpClient =
    newBuilder()
        .dns(GuardedDns(Dns.SYSTEM, policy))
        // A shorter limit the caller already set (search_web's 8 s page reads) is kept.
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
 *   connection may be one an earlier hop of the same call opened, reused without a new lookup.
 */
fun checkEgressHop(host: String, proxy: Proxy.Type?, address: InetAddress?, policy: PrivateAddressPolicy) {
    if (hostIsBlockedLiteral(host, policy)) throw UnknownHostException("blocked_private_address: $host")
    if (proxy != null && proxy != Proxy.Type.DIRECT) {
        if (!policy.allowsAnyPrivate) checkProxiedHost(host, policy = policy)
        return
    }
    if (address != null && address.isBlockedTarget() && !policy.allowsPrivate(host, address)) {
        throw UnknownHostException("blocked_private_address: $host resolves to ${address.hostAddress}")
    }
}

fun effectiveCallTimeoutMs(existingMs: Long, requestedMs: Long): Long =
    if (existingMs in 1 until requestedMs) existingMs else requestedMs

private val LAN_NAME_SUFFIXES = listOf(".local", ".lan", ".home", ".internal", ".localdomain", ".home.arpa", ".localhost")

/**
 * A name only the local network answers: a single label, `localhost`, or a LAN-only suffix. Not
 * for IP literals. [checkProxiedHost] refuses it on a proxied hop and the app's in-app proxy sends
 * it direct, from this one list so the two cannot drift apart.
 */
fun isLanName(host: String): Boolean {
    val name = host.lowercase().trimEnd('.')
    return '.' !in name || name == "localhost" || LAN_NAME_SUFFIXES.any { name.endsWith(it) }
}

/**
 * The check [GuardedDns] would have made, for a host a proxy is about to resolve. A single-label
 * name, `localhost`, or a LAN-only suffix is refused outright; any other name is resolved on the
 * phone and refused when it points at a private address. A name the phone cannot resolve at all
 * is left to the proxy (that is often why a proxy is configured), so this narrows rather than
 * closes the gap for a proxy that sits inside a LAN. A host [policy] allows passes.
 */
fun checkProxiedHost(host: String, dns: Dns = Dns.SYSTEM, policy: PrivateAddressPolicy = PrivateAddressPolicy.PUBLIC_ONLY) {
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

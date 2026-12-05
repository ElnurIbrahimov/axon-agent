package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.serverUrl
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.net.GuardedDns
import me.rerere.rikkahub.data.ai.net.MyServers
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.net.URI

/**
 * Endpoint policy for the OAuth URLs a remote MCP server declares (RFC 9728 / RFC 8414):
 * the `resource_metadata` probe URL from a 401 `WWW-Authenticate` header, protected-resource
 * and authorization-server metadata URLs, and the registration / authorization / token
 * endpoints used for dynamic client registration, code exchange and refresh.
 *
 * Those URLs were consumed verbatim - discovery probed
 * arbitrary URLs automatically, credential POSTs could go to attacker-chosen hosts (in
 * cleartext where the base config allows), and OkHttp followed redirects on POSTs. This
 * validator is the single gate every server-declared endpoint passes BEFORE any request is
 * made.
 *
 * Rules:
 *  1. `http`/`https` only; no userinfo; no fragment; a host must be present.
 *  2. Private/loopback/blocked hosts (loopback, RFC1918, link-local incl. 169.254.169.254,
 *     CGNAT, IPv6 unique-local) are accepted only when they are the SAME host:port as the
 *     configured server - keeping the documented self-hosted/termux workflow working while
 *     refusing blind SSRF to other local targets.
 *  3. Cleartext `http` is accepted only on the same host:port as the configured server (the
 *     trust origin the user already accepted); every other endpoint must be `https`.
 *
 * Cross-host PUBLIC https endpoints remain allowed: an authorization server legitimately
 * lives on a different origin than the resource server (that is the discovery flow working
 * as designed). Name-based DNS enforcement still happens at dial time via GuardedDns.
 *
 * Returns null when acceptable, otherwise a message prefixed with the rejection code
 * (`empty_endpoint`, `invalid_endpoint`, `unsupported_endpoint_scheme`, `userinfo_endpoint`,
 * `fragment_endpoint`, `private_endpoint`, `cleartext_endpoint`).
 */
object McpEndpointPolicy {

    fun validateEndpoint(raw: String, serverUrl: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "empty_endpoint: blank endpoint url"
        val uri = try {
            URI(trimmed)
        } catch (t: Throwable) {
            return "invalid_endpoint: could not parse '${trimmed.take(120)}'"
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return "unsupported_endpoint_scheme: only http/https are accepted; got '${scheme ?: "(none)"}'"
        }
        val host = normalizedHost(uri)
            ?: return "invalid_endpoint: missing or invalid host in '$trimmed'"
        if (uri.userInfo != null) return "userinfo_endpoint: credentials in the url are not allowed"
        if (uri.fragment != null) return "fragment_endpoint: endpoint urls must not carry a fragment"

        val server = runCatching { URI(serverUrl.trim()) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        val sameOrigin = server != null &&
            normalizedHost(server) == host &&
            effectivePort(server) == effectivePort(uri)

        if (!sameOrigin && isPrivateHost(host)) {
            return "private_endpoint: $host is a private/loopback target and not the configured server origin"
        }
        if (scheme == "http" && !sameOrigin) {
            return "cleartext_endpoint: http endpoints must match the configured server origin; use https"
        }
        return null
    }

    /**
     * Hosts refused unless they equal the configured server origin. Literals + `localhost`
     * are caught statically; a private *hostname* (e.g. one resolving to RFC1918) is still
     * enforced at dial time by [GuardedDns][me.rerere.rikkahub.data.ai.net.GuardedDns].
     */
    private fun isPrivateHost(host: String): Boolean =
        McpUrlGuard.isLoopback(host) || hostIsBlockedLiteral(host)

    private fun normalizedHost(uri: URI): String? =
        uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.ifBlank { null }

    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme?.lowercase() == "https") 443 else 80
    }
}

/**
 * The MCP transport's resolver policy: a name may answer with a private address only when it is a
 * configured server's own host (the same-origin rule above) AND he listed it in My servers
 * ([myServers], as stored), so `homeassistant.lan` or a MagicDNS name he listed connects like its IP
 * literal always did (a private IP literal never goes through this resolver at all). A configured
 * public name that rebinds to his LAN or loopback after he approved it, and any other name (an
 * OAuth endpoint, a host someone else's server names), stay public-only. Like My servers, a name
 * never answers with loopback, link-local (cloud metadata), multicast or "any". Both lists are read
 * on every lookup, so a removed server or entry is refused at once. MCP tools never run unattended
 * (ToolApprovalDefaults.allowedUnattended).
 *
 * One exception: a configured server whose host is `localhost` or `*.localhost` (an MCP server in
 * Termux on the phone, `http://localhost:PORT`) may answer with loopback, and only loopback, never
 * his LAN or anything else. It needs no My servers entry (My servers refuses localhost names); it
 * is the MCP transport's rule alone, so web_fetch still never resolves to loopback.
 */
internal fun mcpServerEgress(servers: () -> List<McpServerConfig>, myServers: () -> List<String>): EgressPolicy = object : EgressPolicy {
    override fun allowsPrivate(host: String, address: InetAddress?): Boolean {
        val h = host.lowercase().trimEnd('.')
        val configured = servers().any { it.serverUrl.trim().toHttpUrlOrNull()?.host == h }
        if (h == "localhost" || h.endsWith(".localhost")) return configured && address?.isLoopbackAddress == true
        if (address != null && MyServers.neverReachable(address)) return false
        return configured && MyServers.matches(MyServers.entries(myServers()), h)
    }
}

/**
 * The MCP transport's resolver: [system] behind [mcpServerEgress]. A `localhost` / `*.localhost`
 * name never goes to DNS (RFC 6761): it is 127.0.0.1 and ::1. Android answers `localhost` from its
 * hosts file, but a `*.localhost` name went to the network's DNS, and a hostile Wi-Fi could
 * answer it with a public host. The egress policy then lets loopback through for a configured
 * server's own name only.
 */
internal fun mcpDns(system: Dns, servers: () -> List<McpServerConfig>, myServers: () -> List<String>): Dns {
    val localNamesAreLoopback = Dns { host ->
        val h = host.lowercase().trimEnd('.')
        if (h == "localhost" || h.endsWith(".localhost")) {
            listOf(InetAddress.getByAddress(h, byteArrayOf(127, 0, 0, 1)), InetAddress.getByAddress(h, ByteArray(16).also { it[15] = 1 }))
        } else {
            system.lookup(host)
        }
    }
    return GuardedDns(localNamesAreLoopback, mcpServerEgress(servers, myServers))
}

/**
 * The tool-name prefixes (`mcp__<slug>_<name>__`, buildMcpToolName) of his MCP servers on his own
 * network: a private IP literal (127.0.0.1 for Termux, a LAN address), a `localhost` name, or a
 * name on My servers ([myServers]; the names the transport lets answer privately,
 * [mcpServerEgress]). YOLO's tripwire asks for their tools after outside text.
 */
internal fun privateMcpToolPrefixes(
    servers: List<McpServerConfig>,
    myServers: List<me.rerere.rikkahub.data.ai.net.MyServerEntry>,
): Set<String> = servers.mapNotNullTo(linkedSetOf()) { server ->
    val host = server.serverUrl.trim().toHttpUrlOrNull()?.host ?: return@mapNotNullTo null
    val private = hostIsBlockedLiteral(host) || host == "localhost" || host.endsWith(".localhost") || MyServers.matches(myServers, host)
    if (private) me.rerere.rikkahub.data.ai.mcp.buildMcpToolName(server.id, server.commonOptions.name, "") else null
}

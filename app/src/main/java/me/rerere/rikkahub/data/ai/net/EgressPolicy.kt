package me.rerere.rikkahub.data.ai.net

import me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import java.net.InetAddress

/**
 * Which private addresses (the ones [isBlockedTarget] refuses) a request may reach. [GuardedDns]
 * asks it for every name a hop resolves, [withEgressGuard] for every literal IP and proxied hop,
 * and the headless browser for every load.
 */
interface EgressPolicy {
    /**
     * May a hop to [host], as the URL writes it, reach [address], a private one? [address] is null
     * for a name a proxy resolves (the phone never saw its address).
     */
    fun allowsPrivate(host: String, address: InetAddress?): Boolean

    /**
     * True when [host] is one of his listed servers and this run may reach it: then a saved key may
     * go to it over plain http (see WebFetchKeys).
     */
    fun isMyServer(host: String): Boolean = false

    /** This policy for one request chain (a request and its redirects) whose first hop is [host]. */
    fun startingAt(host: String): EgressPolicy = this

    /**
     * A hop of this chain to [host] passed the checks and is about to be sent ([withEgressGuard]'s
     * interceptor). A chain that left his listed servers may not come back to them.
     */
    fun recordHop(host: String) {}

    /** His listed servers this policy lets the run reach, as he wrote them (for the tool's description). */
    val listed: List<String> get() = emptyList()

    companion object {
        /** Public addresses only: what every tool fetch had before My servers. */
        val PUBLIC_ONLY: EgressPolicy = Constant(false)

        /** Any address (a server he configured himself, like his SearXNG). */
        val ALLOW_PRIVATE: EgressPolicy = Constant(true)

        fun of(allowPrivate: Boolean): EgressPolicy = if (allowPrivate) ALLOW_PRIVATE else PUBLIC_ONLY

        /**
         * My servers (Settings › Network). A hop may reach a private address only when the run is
         * [interactive] (an in-app chat or his Telegram chat; never cron, workflows, sub-agents,
         * RUN_TASK or RUN_JOB), the hop's host as written is listed, and the chain's first host was
         * listed, and so was every hop before it. A name entry allows whatever private address the
         * name resolves to (never loopback, link-local or multicast); an IP or range entry only a
         * URL that writes that literal. So a public page can't redirect into his network, a listed
         * server can't redirect to an unlisted private host or bounce through a public page into
         * another listed one, and an unlisted name answering with a listed IP (DNS rebinding) is
         * refused.
         */
        fun myServers(entries: List<MyServerEntry>, interactive: Boolean): EgressPolicy =
            if (entries.isEmpty() || !interactive) PUBLIC_ONLY else MyServersPolicy(entries, chainStart = null)
    }

    private class Constant(private val allow: Boolean) : EgressPolicy {
        override fun allowsPrivate(host: String, address: InetAddress?) = allow
    }
}

/**
 * [EgressPolicy.myServers], bound to a chain once [startingAt] names its first host. A bound chain
 * remembers when a hop left his listed servers ([recordHop]): after that no hop may reach a private
 * address, so an open redirect on a listed server can't bounce through a public page into another.
 */
private class MyServersPolicy(private val entries: List<MyServerEntry>, private val chainStart: String?) : EgressPolicy {

    @Volatile
    private var leftMyServers = false

    override fun startingAt(host: String): EgressPolicy = MyServersPolicy(entries, host)

    override fun recordHop(host: String) {
        if (chainStart != null && !MyServers.matches(entries, host)) leftMyServers = true
    }

    override val listed: List<String> get() = entries.map { it.text }

    override fun isMyServer(host: String): Boolean =
        !leftMyServers && MyServers.matches(entries, chainStart ?: host) && MyServers.matches(entries, host)

    override fun allowsPrivate(host: String, address: InetAddress?): Boolean =
        isMyServer(host) && (address == null || !MyServers.neverReachable(address))
}

/**
 * The policy for a tool call from [context]: his listed servers ([myServers], as stored) in a run he
 * is present for ([isInteractiveCaller]), public addresses only in any other.
 */
fun egressPolicyFor(myServers: List<String>, context: ToolInvocationContext?): EgressPolicy =
    EgressPolicy.myServers(MyServers.entries(myServers), isInteractiveCaller(context))

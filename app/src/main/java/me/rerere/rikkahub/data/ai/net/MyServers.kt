package me.rerere.rikkahub.data.ai.net

import me.rerere.common.net.isIpLiteral
import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard
import me.rerere.rikkahub.data.datastore.secure.HttpKeyStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * One line of Settings › Network › My servers: a host he lists so the built-in web tool may reach it
 * on his own network (see [EgressPolicy]). [text] is what the list stores and shows.
 */
sealed interface MyServerEntry {
    val text: String

    /** One exact name: `nas.lan`, `nas`, `pi.tail1234.ts.net`. Whatever private address it resolves to. */
    data class Name(val name: String) : MyServerEntry {
        override val text: String get() = name
    }

    /** `*.suffix`: every name below [suffix] (not the suffix itself). */
    data class Suffix(val suffix: String) : MyServerEntry {
        override val text: String get() = "*.$suffix"
    }

    /** One IP: only a URL that writes this literal address. */
    data class Ip(val address: InetAddress, override val text: String) : MyServerEntry

    /** A CIDR range: only URLs that write a literal address inside it. */
    data class Range(val network: InetAddress, val prefix: Int, override val text: String) : MyServerEntry
}

/** Why an entry was not saved. */
enum class MyServerRefusal {
    /** Not a name, an IP or a CIDR range. */
    NOT_A_HOST,

    /** Every address (`0/0`), an IPv4 range wider than /16, an IPv6 range wider than /48, or a bare `*`. */
    TOO_BROAD,

    /** Loopback, link-local (169.254.169.254 included), multicast or "any": never a server of his. */
    NEVER_REACHABLE,

    /** A 100.64.0.0/10 range wider than /24: the carrier's NAT, shared with strangers. */
    CARRIER_NAT,

    /** A star over a public suffix (`*.com`, `*.ts.net`): anyone can make a name under it. */
    BROAD_WILDCARD,
}

sealed interface MyServerParse {
    data class Ok(val entry: MyServerEntry) : MyServerParse
    data class Refused(val reason: MyServerRefusal) : MyServerParse
}

object MyServers {

    /** Suffixes only his own network answers for, where a star is fine (`*.lan`, `*.home.arpa`). */
    private val LAN_SUFFIXES = listOf("lan", "local", "home", "internal", "localdomain", "home.arpa")

    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val DIGITS_AND_DOTS = Regex("""^[0-9.]+$""")
    private val PORT_SUFFIX = Regex(""":\d{1,5}$""")

    /** [raw] as a list entry, or why it is refused. A pasted URL is cut to its host. */
    fun parse(raw: String): MyServerParse {
        var text = raw.trim()
        if (text.isEmpty()) return refused(MyServerRefusal.NOT_A_HOST)
        if ("://" in text) text = text.toHttpUrlOrNull()?.host ?: return refused(MyServerRefusal.NOT_A_HOST)
        text = text.lowercase()
        // "nas.lan:8080", "192.168.1.5:8080" or "[fd00::5]:8080": an entry covers every port.
        if (text.startsWith("[") && "]:" in text) text = text.substringBefore("]:") + "]"
        PORT_SUFFIX.find(text)?.let { if (text.count { it == ':' } == 1) text = text.removeRange(it.range) }
        text = text.trimEnd('.')
        if (text == "*") return refused(MyServerRefusal.TOO_BROAD)
        if ('/' in text) return parseRange(text)
        val bare = text.removePrefix("[").removeSuffix("]")
        literal(bare)?.let { return parseIp(it) }
        if (IPV4.matches(bare) || DIGITS_AND_DOTS.matches(bare) || ':' in bare) return refused(MyServerRefusal.NOT_A_HOST)
        return if (text.startsWith("*.")) parseSuffix(text.removePrefix("*.")) else parseName(text)
    }

    /** The entries of a stored list that pass [parse] today: an old or restored list is checked again. */
    fun entries(stored: List<String>): List<MyServerEntry> =
        stored.mapNotNull { (parse(it) as? MyServerParse.Ok)?.entry }.distinctBy { it.text }

    /**
     * Each stored entry as stored, with why [entries] drops it today (null: in use). The settings
     * page shows a dropped one as not used, with its reason and Delete, instead of hiding it.
     */
    fun status(stored: List<String>): List<Pair<String, MyServerRefusal?>> =
        stored.map { it to (parse(it) as? MyServerParse.Refused)?.reason }

    /**
     * True when [host], as a URL writes it, is on the list. A name matches only name entries (an
     * unlisted name resolving to a listed IP is not his server); a literal IP matches only IP and
     * range entries.
     */
    fun matches(entries: List<MyServerEntry>, host: String): Boolean {
        if (entries.isEmpty()) return false
        val h = host.lowercase().trimEnd('.').removePrefix("[").removeSuffix("]")
        if (isIpLiteral(h)) {
            val address = literal(h) ?: return false
            return entries.any { entry ->
                when (entry) {
                    is MyServerEntry.Ip -> entry.address == address
                    is MyServerEntry.Range -> inRange(address, entry.network, entry.prefix)
                    else -> false
                }
            }
        }
        return entries.any { entry ->
            when (entry) {
                is MyServerEntry.Name -> entry.name == h
                is MyServerEntry.Suffix -> h.endsWith(".${entry.suffix}")
                else -> false
            }
        }
    }

    /**
     * Loopback, link-local, multicast, "any" or the rest of 0.0.0.0/8 ("this network", never a
     * destination): no entry may reach it, whatever it is called.
     */
    internal fun neverReachable(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress ||
            (address is Inet4Address && address.address[0].toInt() == 0)

    private fun refused(reason: MyServerRefusal) = MyServerParse.Refused(reason)

    private fun parseName(text: String): MyServerParse {
        val host = canonicalName(text) ?: return refused(MyServerRefusal.NOT_A_HOST)
        if (host == "localhost" || host.endsWith(".localhost") || McpUrlGuard.isMetadataHost(host)) {
            return refused(MyServerRefusal.NEVER_REACHABLE)
        }
        return MyServerParse.Ok(MyServerEntry.Name(host))
    }

    private fun parseSuffix(text: String): MyServerParse {
        val suffix = canonicalName(text) ?: return refused(MyServerRefusal.NOT_A_HOST)
        if (suffix == "localhost" || suffix.endsWith(".localhost")) return refused(MyServerRefusal.NEVER_REACHABLE)
        val lanOnly = LAN_SUFFIXES.any { suffix == it || suffix.endsWith(".$it") }
        if (!lanOnly && HttpKeyStore.broadWildcard("*.$suffix") != null) return refused(MyServerRefusal.BROAD_WILDCARD)
        return MyServerParse.Ok(MyServerEntry.Suffix(suffix))
    }

    private fun parseIp(address: InetAddress): MyServerParse {
        if (neverReachable(address)) return refused(MyServerRefusal.NEVER_REACHABLE)
        return MyServerParse.Ok(MyServerEntry.Ip(address, display(address)))
    }

    private fun parseRange(text: String): MyServerParse {
        val (base, bits) = text.split('/', limit = 2).let { it[0].removePrefix("[").removeSuffix("]") to it[1] }
        val prefix = bits.toIntOrNull() ?: return refused(MyServerRefusal.NOT_A_HOST)
        // "0/0" is the usual shorthand for every IPv4 address.
        val address = (if (base == "0") literal("0.0.0.0") else literal(base)) ?: return refused(MyServerRefusal.NOT_A_HOST)
        val v4 = address is Inet4Address
        val width = if (v4) 32 else 128
        if (prefix !in 0..width) return refused(MyServerRefusal.NOT_A_HOST)
        if (prefix < (if (v4) 16 else 48)) return refused(MyServerRefusal.TOO_BROAD)
        val network = masked(address, prefix)
        // Each refused block (127/8, 0/8, 169.254/16, 224/4, fe80::/10, ff00::/8) is at least as wide
        // as any range allowed here, so a range is inside one exactly when its first address is; a
        // range at :: holds both :: and ::1.
        if (neverReachable(network)) return refused(MyServerRefusal.NEVER_REACHABLE)
        if (v4 && prefix < 24 && isCarrierNat(network)) return refused(MyServerRefusal.CARRIER_NAT)
        return MyServerParse.Ok(MyServerEntry.Range(network, prefix, "${display(network)}/$prefix"))
    }

    private fun isCarrierNat(address: InetAddress): Boolean {
        val b = address.address
        return b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xFF) in 64..127
    }

    /** HttpUrl's form of a name (lower case, IDN as punycode), or null when it is not one. */
    private fun canonicalName(text: String): String? {
        if (text.isEmpty() || '*' in text) return null
        return "https://$text/".toHttpUrlOrNull()?.host?.takeUnless { isIpLiteral(it) }
    }

    /** [text] as an IP address when it is an IPv4 dotted quad or an IPv6 literal; never a DNS query. */
    internal fun literal(text: String): InetAddress? {
        if (IPV4.matches(text)) {
            val octets = text.split('.').map { it.toInt() }
            if (octets.any { it > 255 }) return null
            return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() })
        }
        if (':' !in text) return null
        val host = "http://[$text]/".toHttpUrlOrNull()?.host ?: return null
        return try {
            // A literal (HttpUrl just parsed it as one): getByName parses it, no lookup.
            InetAddress.getByName(host)
        } catch (e: UnknownHostException) {
            null
        }
    }

    private fun display(address: InetAddress): String =
        if (address is Inet4Address) address.hostAddress.orEmpty()
        else "http://[${address.hostAddress}]/".toHttpUrlOrNull()?.host ?: address.hostAddress.orEmpty()

    private fun masked(address: InetAddress, prefix: Int): InetAddress {
        val bytes = address.address.copyOf()
        for (i in bytes.indices) {
            val keep = (prefix - i * 8).coerceIn(0, 8)
            bytes[i] = (bytes[i].toInt() and (0xFF shl (8 - keep)) and 0xFF).toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    private fun inRange(address: InetAddress, network: InetAddress, prefix: Int): Boolean {
        if (address.address.size != network.address.size) return false
        return masked(address, prefix) == network
    }
}

package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import java.net.URI

/**
 * Validates MCP server URLs before they get added to the user's persistent config.
 *
 * Two layers of protection beyond what HARDLINE catches:
 *   1. **Scheme guard.** Only `http://` and `https://` accepted. `file://`, `data:`,
 *      `javascript:`, `ftp://`, etc. all rejected — preventing the LLM from adding a server
 *      whose "URL" is actually a path-traversal bait or a side-channel.
 *   2. **Loopback in headless context.** When a tool call is dispatched from a scheduled
 *      job / workflow / sub-agent (anything in [HeadlessConversations]), reject loopback
 *      hosts (`127.0.0.0/8`, `::1`, the literal `localhost`). Rationale: the LLM running
 *      autonomously at 3am should not be able to silently wire itself to a localhost
 *      service it shouldn't talk to. In an interactive context (in-app chat or Telegram
 *      bot), the user is present — loopback is the EXPECTED workflow (Termux + mcp-proxy
 *      on the phone itself), so we allow it.
 *
 * "Headless context" is per call: the calling conversation has no approval channel
 * ([isUnattendedCaller]). It used to be global - any headless conversation anywhere, a cron
 * job or a Telegram turn - so interactive calls were refused whenever another run was active.
 */
object McpUrlGuard {

    sealed class Result {
        data object Ok : Result()
        data class Reject(val error: String, val detail: String) : Result()
    }

    /**
     * Validate a candidate MCP URL.
     *
     * @param url The URL string from the LLM tool argument.
     * @param headless True if the call is being dispatched in a headless (autonomous) context.
     *                 The MCP tool factory derives this from [HeadlessConversations.activeIds].
     */
    fun check(url: String, headless: Boolean): Result {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            return Result.Reject("invalid_url", "url is empty")
        }
        val parsed = try {
            URI(trimmed)
        } catch (t: Throwable) {
            return Result.Reject("invalid_url", "could not parse url: ${t.message ?: t.javaClass.simpleName}")
        }
        val scheme = parsed.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return Result.Reject(
                "unsupported_url_scheme",
                "only http and https are accepted; got '${scheme ?: "(none)"}'"
            )
        }
        val host = parsed.host?.lowercase()
        if (host.isNullOrBlank()) {
            return Result.Reject("invalid_url", "url is missing a host component")
        }
        if (headless && isLoopback(host)) {
            return Result.Reject(
                "loopback_in_headless_context",
                "loopback URLs ($host) require an interactive context; this call is headless"
            )
        }
        // Autonomous LLM runs must not wire themselves to the
        // phone's private network or a cloud metadata endpoint either. Interactive calls
        // keep the expected Termux/LAN workflow; unattended MCP is public-internet only.
        if (headless && isMetadataHost(host)) {
            return Result.Reject(
                "metadata_host_in_headless_context",
                "cloud metadata hosts ($host) are never valid MCP servers, and this call is headless"
            )
        }
        if (headless && isPrivateNetworkLiteral(host)) {
            return Result.Reject(
                "private_network_in_headless_context",
                "private/LAN/link-local addresses ($host) require an interactive context; this call is headless"
            )
        }
        return Result.Ok
    }

    /** Known cloud metadata hostnames (never a legitimate MCP endpoint). */
    private val METADATA_HOSTS = setOf(
        "metadata.google.internal",
        "metadata",
        "instance-data",
        "instance-data.ec2.internal",
        "metadata.azure.com",
    )

    fun isMetadataHost(host: String): Boolean =
        METADATA_HOSTS.contains(host.trimEnd('.').lowercase())

    /**
     * True for literal IPs in loopback/link-local/RFC1918/CGNAT/ULA space. Reuses the
     * egress-guard's address classifier, so the config-time check and the connect-time DNS
     * guard cannot drift apart. Deliberately literal-only: a hostname that DNS-resolves to a
     * private address is caught by [me.rerere.rikkahub.data.ai.net.GuardedDns] at connect
     * time, not here.
     */
    fun isPrivateNetworkLiteral(host: String): Boolean =
        me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral(host.trimEnd('.'))

    /**
     * True if [host] is a loopback address. Catches the three forms the LLM is likely to emit:
     *  - The literal string `localhost`
     *  - IPv4 loopback range `127.0.0.0/8`
     *  - IPv6 loopback `::1` (with or without zone id)
     *
     * We deliberately do NOT do DNS resolution here — a malicious DNS entry that points
     * `internal.attacker-controlled.com` at `127.0.0.1` would still be accepted in the
     * interactive context (where loopback is allowed) and rejected only in headless
     * (where the LLM shouldn't be calling it anyway). DNS-based attacks on the URL guard
     * are out of scope for v1.
     */
    fun isLoopback(host: String): Boolean {
        // URI.host returns IPv6 hosts with brackets on some JDKs (`[::1]`) and without on
        // others (`::1`) — strip both forms before comparing so we don't depend on which
        // platform we're on. Also strip a trailing dot — `localhost.` resolves identical
        // to `localhost` but the regex below wouldn't match it without normalisation.
        val normalized = host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        if (normalized.isEmpty()) return false
        if (normalized == "localhost") return true

        // For anything that LOOKS like an IP literal (only digits/dots, or contains a
        // colon), defer to InetAddress for canonical detection. Critically we only call
        // getByName on strings that are unambiguously IP literals — so no DNS resolution
        // happens. This catches the four documented audit-finding bypasses:
        //   - 0:0:0:0:0:0:0:1 (long-form IPv6 loopback)
        //   - ::ffff:127.0.0.1 (IPv4-mapped IPv6 loopback)
        //   - 0.0.0.0 (any-local — binds locally, treat as loopback for guard purposes)
        //   - 127.x.x.x in any decimal-octet form
        val looksLikeIpLiteral = normalized.contains(':') ||
            normalized.matches(Regex("""[0-9.]+"""))
        if (looksLikeIpLiteral) {
            val addr = runCatching { java.net.InetAddress.getByName(normalized) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            if (addr != null && (addr.isLoopbackAddress || addr.isAnyLocalAddress)) return true
        }
        return false
    }
}

/**
 * Whether a tool call comes from a run with no approval channel (cron, workflow, sub-agent), which
 * is where loopback and cloud-metadata MCP URLs are refused. It used to be "is ANY conversation
 * headless right now", so an in-app or Telegram mcp_add was refused whenever some other run was
 * active. No conversation at all fails closed.
 */
internal fun isUnattendedCaller(conversationId: String?, autoApprove: (kotlin.uuid.Uuid) -> Boolean): Boolean {
    val id = conversationId ?: return true
    return runCatching { autoApprove(kotlin.uuid.Uuid.parse(id)) }.getOrDefault(true)
}

/**
 * A run he is present for: an in-app chat, or his own private Telegram chat with the bot (headless,
 * but its approvals reach him): only the chat whose id is TelegramBotConfig.ownerChatId(), which
 * TelegramBotService marks in OwnerDirectChats. Another whitelisted person's chat or a group is not
 * him, and with no owner chat set no Telegram chat is. The signals the tools already use must all
 * agree: [isUnattendedCaller] (cron, workflows, sub-agents, RUN_TASK and RUN_JOB runs, or no
 * conversation at all) and the headless-but-not-his-channel rule. A turn the app started itself (the
 * room standup, any app-written turn, a Telegram turn from someone else's chat:
 * [HeadlessConversations.inAppTurn]) is not one he is present for either. The one check for My
 * servers, web_fetch's write methods and its keys.
 */
internal fun isInteractiveCaller(context: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext?): Boolean {
    if (context == null) return false
    // Someone other than the owner ([isOthersTurn]): a room bridged to another person's chat has none
    // of the marks below while he types in it, and is still not his alone.
    if (context.othersTurn) return false
    if (context.isHeadless && !context.isOwnerChannel) return false
    return !isUnattendedCaller(context.callerConversationId) {
        HeadlessConversations.shouldAutoApprove(it) || HeadlessConversations.inAppTurn(it) ||
            (context.isHeadless && !me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.contains(it))
    }
}

/**
 * A turn someone other than the owner started (his decision, 2026-12-03): the conversation is bound to
 * a Telegram chat that is not his own private chat with the bot: another person's chat, any group,
 * a room bridged to one, any app-written or sub-agent turn in it; with no owner chat set, any chat
 * (boundToOthersTelegramChat, fail closed). Such a turn gets only OTHERS_SAFE_TOOLS. The in-app
 * chat, his own bot chat and the app's own turns in his conversations are not one. Never
 * isOwnerChannel alone: that is true for groups too.
 */
internal suspend fun isOthersTurn(conversationId: kotlin.uuid.Uuid): Boolean =
    me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId)

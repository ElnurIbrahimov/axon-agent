package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import java.net.ProtocolException
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller
import me.rerere.rikkahub.data.ai.net.FilledSecrets
import me.rerere.rikkahub.data.ai.net.isBlockedTarget
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.secure.HttpKey
import me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo
import me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup
import me.rerere.rikkahub.data.datastore.secure.HttpKeyStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import org.koin.core.context.GlobalContext

/*
 * web_fetch's `{{key:NAME}}`: API keys from Settings › Keys filled in inside execute, after the
 * approval, so the chat, the approval card, ToolUI and the debug log only ever see the
 * placeholder. Kept in this one file (fill, host binding, redirect check, masking) so later
 * changes to WebFetchTool's client or methods keep it whole.
 */

/** Any `{{key:…}}`; the name is checked separately so a bad one is refused, not sent as text. */
internal val KEY_PLACEHOLDER = Regex("""\{\{key:([^{}]*)\}\}""")

/** A header value that is exactly `Basic {{key:NAME}}`. */
private val BASIC_PLACEHOLDER = Regex("""^\s*[Bb][Aa][Ss][Ii][Cc]\s+\{\{key:([^{}]*)\}\}\s*$""")

internal const val KEY_REDIRECT_REFUSED = "key_redirect_refused"
internal const val KEY_REQUIRES_HTTPS = "key_requires_https"

/** The key names a web_fetch call uses (URL and header values), for its approval sentence. */
internal fun webFetchKeyNames(args: JsonObject?): List<String> {
    if (args == null) return emptyList()
    val url = (args["url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val headerValues = (args["headers"] as? JsonObject)?.values
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    return (listOf(url) + headerValues)
        .flatMap { text -> KEY_PLACEHOLDER.findAll(text).map { it.groupValues[1] } }
        .distinct()
}

/**
 * The refusal for a call whose keys may not go where it sends them, judged on names and hosts
 * alone, so no key is opened: a name with no saved key ([saved]), or a URL host one of its keys
 * is not bound to. The host is read from [url] as written: a placeholder can't sit in the host,
 * so filling the keys in never changes it. Null when every key may go there, or when [url] has no
 * host to judge (the fill refuses such a URL on its own). Names the key and the host, never a value.
 */
internal fun webFetchKeyBindingRefusal(url: String, names: List<String>, saved: List<HttpKeyInfo>): KeyFill.Refused? {
    val byName = saved.associateBy { it.name }
    names.firstOrNull { it !in byName }?.let { name ->
        return refusal(
            "unknown_key",
            "No saved key is named '$name'. Saved keys: ${saved.joinToString { it.name }.ifEmpty { "none" }}.",
            "Use one of the saved key names, or ask the user to add the key in Settings › Keys.",
        )
    }
    val host = url.toHttpUrlOrNull()?.host ?: return null
    names.mapNotNull { byName[it] }.firstOrNull { !HttpKeyStore.hostAllowed(it.hosts, host) }?.let { key ->
        return refusal(
            "key_host_refused",
            "Key '${key.name}' may only be sent to ${key.hosts.joinToString(", ")}, not $host.",
            "Use the key only with its own hosts, or ask the user to add $host to it in Settings › Keys.",
        )
    }
    return null
}

/**
 * True when web_fetch refuses this call over its keys before sending anything: it names a key
 * with no saved entry, or a key not bound to the URL's host ([webFetchKeyBindingRefusal]). Its
 * approval card is skipped, so he is never asked to allow a request the app then refuses anyway.
 * A call with no `{{key:…}}`, or no readable Settings › Keys, is false and asks as before.
 */
internal fun webFetchKeyCallRefused(
    toolName: String,
    args: JsonElement,
    saved: () -> List<HttpKeyInfo>? = ::savedHttpKeys,
): Boolean {
    if (toolName != "web_fetch") return false
    val obj = args as? JsonObject ?: return false
    val names = webFetchKeyNames(obj)
    if (names.isEmpty()) return false
    val keys = saved() ?: return false
    val url = (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    return webFetchKeyBindingRefusal(url, names, keys) != null
}

/** Settings › Keys' names and hosts (never a value); null when the store can't be read. */
private fun savedHttpKeys(): List<HttpKeyInfo>? = try {
    GlobalContext.getOrNull()?.getOrNull<HttpKeyStore>()?.list()
} catch (e: Exception) {
    Log.w("WebFetchKeys", "Settings › Keys unreadable; the web_fetch card asks as usual", e)
    null
}

/** Metadata on a keyed web_fetch whose card [webFetchKeyCallRefused] skipped. */
internal const val KEY_REFUSED_UNASKED_KEY = "web_fetch_key_refused_unasked"

internal fun markedKeyRefusedUnasked(tool: UIMessagePart.Tool): UIMessagePart.Tool = tool.copy(
    metadata = JsonObject(tool.metadata.orEmpty() + (KEY_REFUSED_UNASKED_KEY to JsonPrimitive(true))),
)

/**
 * Just before a [markedKeyRefusedUnasked] call runs: null while the tool still refuses it over its
 * keys (it runs into that refusal and sends nothing). When Settings › Keys changed since it was
 * proposed (a sibling's card waited) so it would now go out, the refusal to give instead: he never
 * saw its card.
 */
internal fun keyRefusedUnaskedRecheck(
    tool: UIMessagePart.Tool,
    saved: () -> List<HttpKeyInfo>? = ::savedHttpKeys,
): String? {
    if (tool.metadata?.get(KEY_REFUSED_UNASKED_KEY) == null) return null
    if (webFetchKeyCallRefused(tool.toolName, tool.inputAsJson(), saved)) return null
    return buildJsonObject {
        put("error", "key_binding_changed")
        put("detail", "Settings › Keys changed after this call was proposed. It was not sent, and the user has not approved it.")
        put("recovery", "Propose the call again so the user can approve it.")
    }.toString()
}

/**
 * The keys web_fetch may fill in this run: only in a run he is present for (isInteractiveCaller, the
 * same check as My servers and web_fetch's writes). A chat in the app, or his own private Telegram
 * chat with the bot, gets them; sub-agents, cron jobs, workflows, RUN_TASK runs, a turn the app
 * started, and someone else's or a group's Telegram chat get none, so a page a sub-agent reads can't
 * turn its "read pages" grant into "read his private APIs". The one exception is a scheduled job's
 * pinned web_fetch: that exact call, and no other ([webFetchKeyedCallGate]).
 */
internal fun webFetchKeysFor(context: ToolInvocationContext?, keys: HttpKeyLookup): HttpKeyLookup? =
    if (!isInteractiveCaller(context) && context?.pinnedCalls.orEmpty().none { it.startsWith(WEB_FETCH_SIGNATURE) }) {
        null
    } else {
        keys
    }

/**
 * Which web_fetch calls of this run may fill keys: every call in a run he is present for; in any
 * other run only a call he pinned on the job, exactly as pinned (the pin holds the `{{key:NAME}}`
 * placeholder, not the value). A parked run's one-time approval is not a pin.
 */
internal fun webFetchKeyedCallGate(context: ToolInvocationContext?): (JsonElement) -> Boolean =
    if (!isInteractiveCaller(context)) {
        val pinned: Set<String> = context?.pinnedCalls.orEmpty()
        val gate: (JsonElement) -> Boolean = { input -> me.rerere.rikkahub.data.ai.canonicalToolSignature("web_fetch", input.toString()) in pinned }
        gate
    } else {
        { true }
    }

private const val WEB_FETCH_SIGNATURE = "web_fetch::"

/** The paragraph web_fetch's description gets when he has saved keys: names and hosts, never values. */
internal fun webFetchKeysDescription(keys: HttpKeyLookup?): String {
    val saved = keys?.list().orEmpty()
    if (saved.isEmpty()) return ""
    val listing = saved.joinToString("; ") { "${it.name} (${it.hosts.joinToString(", ")})" }
    return " Saved API keys: write {{key:NAME}} in the URL path or query or in a header value " +
        "(e.g. Authorization: Bearer {{key:NAME}}); the phone fills the value in when the request " +
        "runs, only over https (plain http only to the user's own listed servers) and only for that key's hosts, " +
        "and you never see it. Never ask the user to paste a key " +
        "into the chat; new keys are added in Settings › Keys. Keys: $listing."
}

internal sealed interface KeyFill {
    /** Nothing in the call names a key: the request goes out exactly as before. */
    data object None : KeyFill

    data class Refused(val envelope: String) : KeyFill

    data class Filled(
        val url: String,
        val headers: List<Pair<String, String>>,
        val keys: List<HttpKey>,
        val secrets: FilledSecrets,
    ) : KeyFill {
        // The URL and headers carry the filled values: never print them.
        override fun toString(): String = "Filled(keys=${keys.map { it.name }}, headers=${headers.map { it.first }})"
    }
}

private fun refusal(error: String, detail: String, recovery: String) = KeyFill.Refused(
    buildJsonObject {
        put("error", error)
        put("detail", detail)
        put("recovery", recovery)
    }.toString(),
)

private val PLACEMENT_RECOVERY =
    "Put {{key:NAME}} only in the URL path or query, or in a header value (no Host or Range header)."

/**
 * Fills every `{{key:NAME}}` in [url] and [headers]. Refuses a placeholder in the body, the URL's
 * host, user part or fragment, a header name, or with a Host header present; a name with no saved
 * key; a URL whose host (after HttpUrl normalisation) is not one of each key's hosts; and plain http
 * to any host but one of his listed servers this run may reach ([cleartextAllowed], My servers).
 */
internal fun fillWebFetchKeys(
    url: String,
    headers: List<Pair<String, String>>,
    body: String?,
    lookup: HttpKeyLookup?,
    cleartextAllowed: (host: String) -> Boolean = { false },
): KeyFill {
    val inUrl = KEY_PLACEHOLDER.findAll(url).toList()
    val inHeaderValues = headers.flatMap { (_, v) -> KEY_PLACEHOLDER.findAll(v).toList() }
    val inHeaderNames = headers.any { (n, _) -> KEY_PLACEHOLDER.containsMatchIn(n) }
    val inBody = body?.let { KEY_PLACEHOLDER.containsMatchIn(it) } == true
    if (inUrl.isEmpty() && inHeaderValues.isEmpty() && !inHeaderNames && !inBody) return KeyFill.None

    if (inBody) {
        return refusal("key_placement_refused", "A key placeholder cannot go in the request body.", PLACEMENT_RECOVERY)
    }
    if (inHeaderNames) {
        return refusal("key_placement_refused", "A key placeholder cannot be a header name.", PLACEMENT_RECOVERY)
    }
    if (headers.any { (n, _) -> n.trim().equals("Host", ignoreCase = true) }) {
        // A Host header would send the key to a virtual host the key's host binding never saw.
        return refusal("key_placement_refused", "A request that uses a key cannot set its own Host header.", PLACEMENT_RECOVERY)
    }
    if (headers.any { (n, _) -> n.trim().equals("Range", ignoreCase = true) }) {
        // A byte range could make an echo return the value in pieces no mask matches.
        return refusal("key_placement_refused", "A request that uses a key cannot ask for a byte range.", PLACEMENT_RECOVERY)
    }
    val authorityStart = url.indexOf("://").let { if (it < 0) 0 else it + 3 }
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).let { if (it < 0) url.length else it }
    val fragmentStart = url.indexOf('#', authorityEnd).let { if (it < 0) url.length else it }
    if (inUrl.any { it.range.first < authorityEnd || it.range.first >= fragmentStart }) {
        return refusal(
            "key_placement_refused",
            "A key placeholder cannot go in the URL's host, user part or fragment.",
            PLACEMENT_RECOVERY,
        )
    }

    val names = (inUrl + inHeaderValues).map { it.groupValues[1] }.distinct()
    // Names and hosts first: a call refused for them never opens a key.
    webFetchKeyBindingRefusal(url, names, lookup?.list().orEmpty())?.let { return it }
    val keys = names.map { name ->
        // Listed, but this phone can't open it (its Keystore key is gone, or it was rebound).
        lookup?.get(name) ?: return refusal(
            "key_unavailable",
            "The phone couldn't open the saved key '$name'.",
            "Ask the user to re-enter it in Settings › Keys.",
        )
    }
    val byName = keys.associateBy { it.name }

    val filledUrl = KEY_PLACEHOLDER.replace(url) { m -> FilledSecrets.percentEncode(byName.getValue(m.groupValues[1]).value) }
    val parsed = filledUrl.toHttpUrlOrNull()
        ?: return refusal("bad_url", "The URL could not be read once its key was filled in.", "Check the URL.")
    if (!parsed.isHttps && !cleartextAllowed(parsed.host)) {
        // On plain http anyone on the network path reads the key: only his own listed server, on
        // his own network, may get one that way.
        return refusal(
            KEY_REQUIRES_HTTPS,
            "A key is only ever sent over https (plain http only to a server on the user's My servers list); " +
                "this URL is ${parsed.scheme}.",
            "Use the https:// address of the API.",
        )
    }
    // The opened keys' own hosts (sealed with each value) have the last word, should the Keys page
    // have changed since the check above.
    webFetchKeyBindingRefusal(filledUrl, names, keys.map { HttpKeyInfo(it.name, it.hosts) })?.let { return it }

    val basicNames = mutableSetOf<String>()
    val filledHeaders = headers.map { (name, value) ->
        val basic = BASIC_PLACEHOLDER.find(value)
        val filled = if (basic != null && ':' in byName.getValue(basic.groupValues[1]).value) {
            // Basic auth wants base64(user:pass); a key saved as user:pass is encoded here.
            basicNames += basic.groupValues[1]
            "Basic " + Base64.getEncoder().encodeToString(byName.getValue(basic.groupValues[1]).value.toByteArray(Charsets.UTF_8))
        } else {
            KEY_PLACEHOLDER.replace(value) { m -> byName.getValue(m.groupValues[1]).value }
        }
        name to filled
    }
    return KeyFill.Filled(filledUrl, filledHeaders, keys, FilledSecrets(keys.associate { it.name to it.value }, basicNames))
}

/**
 * Plain http may carry a filled key only to one of his listed servers this run may reach
 * ([cleartextAllowed], My servers), on a direct connection (no proxy reads it on the way) to the
 * private address the name resolved to: a listed name that answered with a public address (split
 * horizon DNS away from home, a resolver that answers any name, a public IP he listed) would send it
 * across the internet in cleartext.
 */
internal fun cleartextKeyRouteAllowed(
    host: String,
    proxy: java.net.Proxy.Type?,
    address: java.net.InetAddress?,
    cleartextAllowed: (host: String) -> Boolean,
): Boolean = cleartextAllowed(host) && proxy == java.net.Proxy.Type.DIRECT && address != null && address.isBlockedTarget()

/**
 * The resolver for a keyed plain-http call: for one of his listed servers the call may reach
 * ([EgressPolicy.isMyServer]), only its private answers, so a NAS whose name also answers with a
 * global IPv6 address is dialled on its private address and gets the key instead of a refusal. With
 * no private answer left, the answers stay as they are and the hop is refused
 * ([cleartextKeyRouteAllowed]). Every other host resolves as before.
 */
internal fun keyedCleartextDns(delegate: okhttp3.Dns, policy: me.rerere.rikkahub.data.ai.net.EgressPolicy): okhttp3.Dns =
    okhttp3.Dns { host ->
        val answers = delegate.lookup(host)
        if (!policy.isMyServer(host)) return@Dns answers
        answers.filter { it.isBlockedTarget() }.ifEmpty { answers }
    }

/**
 * Network interceptor for a keyed call: every hop, redirects included, must be https (or plain http
 * to one of his listed servers the call may reach, straight to its private address,
 * [cleartextKeyRouteAllowed]) and go to a host each filled key is bound to. OkHttp strips only
 * Authorization on a cross-host redirect, and nothing on an https-to-http one, so any other keyed
 * header would ride along. A network interceptor runs once the connection is open and before the
 * request is written, so a refused hop sends nothing. A ProtocolException is not retried on another
 * route.
 */
internal class KeyRedirectGuard(
    private val keys: List<HttpKey>,
    private val cleartextAllowed: (host: String) -> Boolean = { false },
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val url = chain.request().url
        val route = chain.connection()?.route()
        if (!url.isHttps && !cleartextKeyRouteAllowed(url.host, route?.proxy?.type(), route?.socketAddress?.address, cleartextAllowed)) {
            throw ProtocolException("$KEY_REQUIRES_HTTPS: ${url.scheme}://${url.host} would carry the key in cleartext")
        }
        val host = url.host
        val unbound = keys.filterNot { HttpKeyStore.hostAllowed(it.hosts, host) }
        if (unbound.isNotEmpty()) {
            throw ProtocolException("$KEY_REDIRECT_REFUSED: a redirect to $host would carry key ${unbound.joinToString { it.name }}")
        }
        return chain.proceed(chain.request())
    }
}

/** A refused redirect hop ([KeyRedirectGuard]'s message), as web_fetch reports it; null for any other failure. */
internal fun keyRedirectRefusedEnvelope(detail: String): String? = when {
    detail.startsWith(KEY_REQUIRES_HTTPS) -> buildJsonObject {
        put("error", KEY_REQUIRES_HTTPS)
        put("detail", detail)
        put(
            "recovery",
            "Plain http carries a key only straight to one of the user's listed servers on their own " +
                "network; this hop was a redirect to plain http, went through a proxy, or reached a public " +
                "address. The request stopped before the key was sent. Use the API's https address.",
        )
    }.toString()
    detail.startsWith(KEY_REDIRECT_REFUSED) -> buildJsonObject {
        put("error", KEY_REDIRECT_REFUSED)
        put("detail", detail)
        put(
            "recovery",
            "The server redirected to a host the key is not bound to; the request stopped before the key " +
                "was sent there. Fetch the final URL without the key, or ask the user to add that host to " +
                "the key in Settings › Keys.",
        )
    }.toString()
    else -> null
}

/**
 * [text] (a JSON envelope) with every filled value masked in each string value. Field names are
 * left alone: they are the envelope's own, or response header names already masked where the
 * headers were read, so a value that spells "final_url" can't rename or merge fields.
 */
internal fun maskEnvelope(text: String, secrets: FilledSecrets): String = try {
    maskElement(Json.parseToJsonElement(text), secrets).toString()
} catch (e: SerializationException) {
    secrets.mask(text)
} catch (e: IllegalArgumentException) {
    secrets.mask(text)
}

private fun maskElement(element: JsonElement, secrets: FilledSecrets): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { (_, v) -> maskElement(v, secrets) })
    is JsonArray -> JsonArray(element.map { maskElement(it, secrets) })
    is JsonPrimitive -> if (element.isString) JsonPrimitive(secrets.mask(element.content)) else element
}

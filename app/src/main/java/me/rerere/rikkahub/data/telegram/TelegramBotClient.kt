package me.rerere.rikkahub.data.telegram

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal Telegram Bot API client. Direct HTTPS calls per https://core.telegram.org/bots/api —
 * no third-party bot framework. Returns parsed JSON `result` on success, throws TelegramApiException
 * on Telegram-side errors. Long-poll-friendly: getUpdates uses a separate OkHttpClient with a
 * read-timeout long enough to honor the server-side timeout.
 */
/**
 * Telegram Bot API non-2xx envelope. `retryAfterSec` is set when the server returned
 * `parameters: { retry_after }` on a 429 — callers can honor flood-wait timing precisely
 * instead of guessing a backoff.
 */
class TelegramApiException(
    val errorCode: Int,
    val description: String,
    val retryAfterSec: Int? = null,
) : RuntimeException("Telegram API $errorCode: $description")

/** The whole-call deadline of a large upload (a backup near the 50 MB limit on a slow uplink). */
internal const val LONG_UPLOAD_MINUTES = 40L

/**
 * Resolves a [TelegramBotConfig]'s proxy fields to a [Proxy], scoped to TelegramBotClient's
 * own OkHttp clients only. Returns null when disabled, or when enabled with a blank host or a
 * port outside 1..65535 — callers must log that case and continue without a proxy rather than
 * crash the bot service. Authenticated SOCKS5 is intentionally unsupported (see
 * [TelegramBotConfig] doc); HTTP-proxy basic auth is applied separately via proxyAuthenticator.
 */
internal fun telegramProxyOrNull(cfg: TelegramBotConfig): Proxy? {
    if (!cfg.proxyEnabled) return null
    if (cfg.proxyHost.isBlank() || cfg.proxyPort !in 1..65535) return null
    val type = if (cfg.proxyType == "HTTP") Proxy.Type.HTTP else Proxy.Type.SOCKS
    return Proxy(type, InetSocketAddress.createUnresolved(cfg.proxyHost, cfg.proxyPort))
}

/** The Bot API sendMessage body. Link previews are always off. */
internal fun sendMessageBody(
    chatId: Long,
    text: String,
    parseMode: String? = null,
    replyToMessageId: Long? = null,
    replyMarkup: JsonObject? = null,
): JsonObject = buildJsonObject {
    put("chat_id", chatId)
    put("text", text)
    if (parseMode != null) put("parse_mode", parseMode)
    // Bot API 7.0 replaced `reply_to_message_id` with the `reply_parameters` object,
    // which carries the same `message_id` plus optional cross-chat / fallback fields.
    // The legacy field is still accepted by the server, but the documented shape is
    // `reply_parameters` and that is what we now send.
    if (replyToMessageId != null) {
        put("reply_parameters", buildJsonObject {
            put("message_id", replyToMessageId)
        })
    }
    // reply_markup carries the inline keyboard JSON used for tool-approval prompts.
    // Format: {"inline_keyboard": [[{"text": "...", "callback_data": "..."}, ...]]}.
    // Telegram caps callback_data at 64 bytes per button.
    if (replyMarkup != null) put("reply_markup", replyMarkup)
    // A reply's first link would otherwise be fetched by Telegram's servers for a preview:
    // an injected URL could carry data out with no tool call. Previews stay off.
    put("link_preview_options", buildJsonObject { put("is_disabled", true) })
}

class TelegramBotClient(
    private val tokenProvider: () -> String,
    private val proxyConfigProvider: () -> TelegramBotConfig,
    /** Tests only: answers the Bot API calls in place of the network. */
    private val interceptor: okhttp3.Interceptor? = null,
) {
    private val tag = "TelegramBotClient"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /**
     * The proxy is read when the clients are built, not per request like the token: OkHttp bakes
     * it into the client. This client lives for the whole process, so a proxy change used to
     * need the app killed; [reloadProxy] rebuilds the clients and runs whenever the bot starts.
     */
    private class Clients(val short: OkHttpClient, val poll: OkHttpClient)

    @Volatile private var clients: Clients = buildClients()
    private val shortClient: OkHttpClient get() = clients.short
    private val pollClient: OkHttpClient get() = clients.poll

    /** Re-reads the proxy settings and rebuilds the HTTP clients; calls in flight finish on the old ones. */
    fun reloadProxy() {
        clients = buildClients()
    }

    private fun buildClients(): Clients {
        val proxyConfig = runCatching { proxyConfigProvider() }
            .onFailure { Log.w(tag, "could not read the proxy settings; continuing without a proxy", it) }
            .getOrDefault(TelegramBotConfig())
        val resolvedProxy = telegramProxyOrNull(proxyConfig)
        if (proxyConfig.proxyEnabled && resolvedProxy == null) {
            Log.w(tag, "Telegram proxy enabled but host/port invalid; continuing without a proxy")
        }
        fun OkHttpClient.Builder.applyTelegramProxy(): OkHttpClient.Builder = apply {
            val p = resolvedProxy ?: return@apply
            proxy(p)
            if (proxyConfig.proxyType == "HTTP" && proxyConfig.proxyUsername.isNotBlank()) {
                val credential = Credentials.basic(proxyConfig.proxyUsername, proxyConfig.proxyPassword)
                proxyAuthenticator { _, response ->
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            }
        }
        val short = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // End-to-end cap. readTimeout only catches gaps BETWEEN bytes; downloadFile streams
            // Telegram-hosted files up to the 50 MB cap, so a path that trickles bytes just under
            // the 30s readTimeout window could stay alive far longer than intended. 10 min is
            // generous enough for a large file on slow mobile data yet bounds the worst case so a
            // stuck call can never wedge the request forever.
            .callTimeout(10, TimeUnit.MINUTES)
            .applyTelegramProxy()
            .apply { interceptor?.let { addInterceptor(it) } }
            .build()
            .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
        val poll = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)   // server-side max 50s + headroom
            // End-to-end cap on the whole call. readTimeout only catches gaps BETWEEN bytes;
            // a hostile/buggy network path can keep the connection alive with periodic single
            // bytes below the readTimeout window and the long-poll never returns. callTimeout
            // is enforced regardless of byte arrival pattern, so the poll-loop can never sit
            // silently for more than ~2 minutes — the catch in pollLoop bumps the backoff and
            // retries. Without this the bot looks dead from the user's POV until the OS
            // eventually evicts the socket.
            .callTimeout(120, TimeUnit.SECONDS)
            .applyTelegramProxy()
            .apply { interceptor?.let { addInterceptor(it) } }
            .build()
            .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
        return Clients(short, poll)
    }

    private fun base() = "https://api.telegram.org/bot${tokenProvider()}"

    /**
     * Replace the live bot token in any string with "***REDACTED***". Used at the boundary
     * of every network call so the token can't escape into a stack trace, IOException
     * message, or crash report. OkHttp generally doesn't include the request URL in its
     * IOException messages, but better safe than sorry — a wrong logging interceptor or a
     * future OkHttp change could otherwise expose the token.
     */
    private fun redactToken(s: String?): String {
        if (s.isNullOrEmpty()) return s.orEmpty()
        val token = try { tokenProvider() } catch (t: Throwable) {
            Log.w(tag, "tokenProvider failed while redacting token", t)
            ""
        }
        return if (token.isNotBlank() && s.contains(token)) s.replace(token, "***REDACTED***") else s
    }

    /** Like [redactToken] but produces a fresh IOException so the (immutable) message is scrubbed. */
    private fun redactException(e: IOException): IOException {
        val msg = e.message
        val token = try { tokenProvider() } catch (t: Throwable) {
            Log.w(tag, "tokenProvider failed while redacting exception", t)
            ""
        }
        if (token.isBlank() || msg == null || !msg.contains(token)) return e
        return IOException(redactToken(msg), e.cause)
    }

    /** Verify the token by calling getMe. Returns the bot info JSON. */
    suspend fun getMe(): JsonObject = call(shortClient, "getMe", buildJsonObject {}).jsonObject

    /**
     * Long-poll for new updates. Suspends up to ~50s on the server side. Returns the array
     * of updates (possibly empty) and the recommended next offset.
     */
    suspend fun getUpdates(offset: Long, timeoutSec: Int = TELEGRAM_LONG_POLL_SEC): JsonArray {
        val body = buildJsonObject {
            put("offset", offset)
            put("timeout", timeoutSec)
            // We handle: inbound messages, inline-keyboard taps, and bot-membership
            // transitions (so we can detect when the user blocks the bot or removes
            // it from a group — the only signal the Bot API gives us before subsequent
            // sendMessage calls start failing). Everything else is dropped by the poll
            // loop's offset bump.
            put("allowed_updates", buildJsonArray {
                add("message")
                add("callback_query")
                add("my_chat_member")
            })
        }
        val res = call(pollClient, "getUpdates", body)
        return res.jsonArray
    }

    suspend fun sendMessage(
        chatId: Long,
        text: String,
        parseMode: String? = null,
        replyToMessageId: Long? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject = sendPrepared(sendMessageBody(chatId, text, parseMode, replyToMessageId, replyMarkup))

    /** Sends a body built by [sendMessageBody]. */
    suspend fun sendPrepared(body: JsonObject): JsonObject = call(shortClient, "sendMessage", body).jsonObject

    /**
     * Acknowledge a callback_query (inline-keyboard tap). Telegram REQUIRES this within
     * ~15s of the callback or the user sees a perpetual loading spinner on the button.
     * The optional [text] shows as a small toast over the chat for ~5s.
     */
    suspend fun answerCallbackQuery(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ): Boolean = try {
        call(shortClient, "answerCallbackQuery", buildJsonObject {
            put("callback_query_id", callbackQueryId)
            if (text != null) put("text", text)
            put("show_alert", showAlert)
        }).jsonPrimitive.boolean
    } catch (_: Throwable) {
        false  // best-effort; the flow doesn't depend on the ack
    }

    /** Show the "typing..." indicator in the user's Telegram chat. Auto-clears after ~5s on
     *  Telegram's side, so callers should re-send periodically while doing long work.
     *  Telegram returns a bare Bool for this method — calling .jsonObject on a JsonPrimitive
     *  throws, which is why earlier revisions silently swallowed every typing-indicator call. */
    suspend fun sendChatAction(chatId: Long, action: String = "typing"): Boolean =
        call(shortClient, "sendChatAction", buildJsonObject {
            put("chat_id", chatId)
            put("action", action)
        }).jsonPrimitive.boolean

    suspend fun sendPhoto(chatId: Long, file: File, caption: String? = null): JsonObject =
        callMultipart(shortClient, "sendPhoto", chatId, "photo", file, "image/jpeg", caption)

    /**
     * Sends [file] as a document named [fileName]. [silent] delivers it without a sound (a backup
     * at night). [longUpload] allows up to [LONG_UPLOAD_MINUTES] for the call instead of the usual
     * 10 minutes: a file near the 50 MB limit can take longer than that on a slow uplink.
     */
    suspend fun sendDocument(
        chatId: Long,
        file: File,
        caption: String? = null,
        fileName: String = file.name,
        silent: Boolean = false,
        longUpload: Boolean = false,
    ): JsonObject {
        val client = if (longUpload) shortClient.newBuilder().callTimeout(LONG_UPLOAD_MINUTES, TimeUnit.MINUTES).build() else shortClient
        return callMultipart(client, "sendDocument", chatId, "document", file, "application/octet-stream", caption, fileName, silent)
    }

    /** Telegram returns Bool for setMyCommands / deleteMyCommands. Calling .jsonObject on a
     *  JsonPrimitive throws — that bug surfaced as "issues setting /commands". */
    suspend fun setMyCommands(commands: List<Pair<String, String>>): Boolean =
        call(shortClient, "setMyCommands", buildJsonObject {
            put("commands", buildJsonArray {
                commands.forEach { (cmd, desc) ->
                    addJsonObject {
                        put("command", cmd)
                        put("description", desc)
                    }
                }
            })
        }).jsonPrimitive.boolean

    suspend fun getMyCommands(): JsonArray =
        call(shortClient, "getMyCommands", buildJsonObject {}).jsonArray

    suspend fun deleteMyCommands(): Boolean =
        call(shortClient, "deleteMyCommands", buildJsonObject {}).jsonPrimitive.boolean

    /**
     * Edit the text of a previously sent bot message in place. Returns the message object on
     * success. Treats Telegram's "message is not modified" error as a benign no-op — that
     * happens during streaming when the latest chunk equals the previously rendered text.
     * Returns null on rate-limit / "message_too_long" / network failure so the caller can
     * fall back to deleting + resending as chunks.
     */
    suspend fun editMessageText(
        chatId: Long,
        messageId: Long,
        text: String,
        parseMode: String? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject? = try {
        call(shortClient, "editMessageText", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("text", text)
            if (parseMode != null) put("parse_mode", parseMode)
            if (replyMarkup != null) put("reply_markup", replyMarkup)
            put("link_preview_options", buildJsonObject { put("is_disabled", true) })
        }).jsonObject
    } catch (e: TelegramApiException) {
        // Soft failures the streaming consumer should treat as "skip this edit":
        //   * "message is not modified" — the rendered text equals the previous chunk;
        //     happens constantly during streaming and is the whole reason this method
        //     returns null instead of throwing.
        //   * "message_too_long" / "MESSAGE_TOO_LONG" — chunk overflow; caller falls
        //     back to deleting + re-sending as multiple shorter messages.
        // Anything else (403 bot was blocked / kicked, 401 token revoked, 5xx upstream)
        // is genuinely fatal: re-throw so the streaming pipeline tears down cleanly
        // instead of silently looping on every chunk.
        val desc = e.description.lowercase()
        val soft = e.errorCode == 400 && (
            desc.contains("not modified") || desc.contains("message_too_long") ||
                desc.contains("message is too long")
        )
        if (soft) null else throw e
    }

    /**
     * Sets the bot's one reaction on a message (Bot API `setMessageReaction`): [emoji] must be one
     * of Telegram's reaction emoji, in Telegram's own form. Throws when Telegram refuses it.
     */
    suspend fun setMessageReaction(chatId: Long, messageId: Long, emoji: String): Boolean =
        call(shortClient, "setMessageReaction", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("reaction", buildJsonArray {
                addJsonObject {
                    put("type", "emoji")
                    put("emoji", emoji)
                }
            })
        }).jsonPrimitive.boolean

    /** Takes the bot's reaction off a message (an empty reaction list). Throws when Telegram refuses it. */
    suspend fun clearMessageReaction(chatId: Long, messageId: Long): Boolean =
        call(shortClient, "setMessageReaction", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("reaction", buildJsonArray {})
        }).jsonPrimitive.boolean

    suspend fun deleteMessage(chatId: Long, messageId: Long): Boolean = try {
        call(shortClient, "deleteMessage", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
        }).jsonPrimitive.boolean
    } catch (_: Throwable) {
        false
    }

    /** Resolve a file_id to a downloadable file_path (Telegram returns it under .result.file_path). */
    suspend fun getFile(fileId: String): JsonObject =
        call(shortClient, "getFile", buildJsonObject { put("file_id", fileId) }).jsonObject

    /** Download a Telegram-hosted file by its relative file_path (returned from getFile). */
    suspend fun downloadFile(filePath: String, dest: File): Unit = withContext(Dispatchers.IO) {
        val url = "https://api.telegram.org/file/bot${tokenProvider()}/$filePath"
        val req = Request.Builder().url(url).get().build()
        try {
            shortClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("downloadFile $filePath -> HTTP ${resp.code}")
                }
                val body = resp.body
                body.byteStream().use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                }
            }
        } catch (e: IOException) {
            throw redactException(e)
        }
    }

    /* ------------ low-level dispatch ------------ */

    private suspend fun call(client: OkHttpClient, method: String, body: JsonObject): kotlinx.serialization.json.JsonElement {
        val req = Request.Builder()
            .url("${base()}/$method")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val raw = client.newCall(req).awaitString()
        val obj = json.parseToJsonElement(raw).jsonObject
        if (obj["ok"]?.jsonPrimitive?.boolean != true) {
            val code = obj["error_code"]?.jsonPrimitive?.intOrNull ?: -1
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            val retryAfter = obj["parameters"]?.jsonObject?.get("retry_after")
                ?.jsonPrimitive?.intOrNull
            throw TelegramApiException(code, desc, retryAfter)
        }
        return obj["result"]!!
    }

    private suspend fun callMultipart(
        client: OkHttpClient,
        method: String,
        chatId: Long,
        fieldName: String,
        file: File,
        mime: String,
        caption: String?,
        fileName: String = file.name,
        silent: Boolean = false,
    ): JsonObject {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId.toString())
            .also { if (caption != null) it.addFormDataPart("caption", caption) }
            .also { if (silent) it.addFormDataPart("disable_notification", "true") }
            .addFormDataPart(fieldName, fileName, file.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("${base()}/$method")
            .post(multipart)
            .build()
        val raw = client.newCall(req).awaitString()
        val obj = json.parseToJsonElement(raw).jsonObject
        if (obj["ok"]?.jsonPrimitive?.boolean != true) {
            val code = obj["error_code"]?.jsonPrimitive?.intOrNull ?: -1
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            val retryAfter = obj["parameters"]?.jsonObject?.get("retry_after")
                ?.jsonPrimitive?.intOrNull
            throw TelegramApiException(code, desc, retryAfter)
        }
        return obj["result"]!!.jsonObject
    }

    private suspend fun Call.awaitString(): String = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Redact the token from any IOException OkHttp surfaces. OkHttp doesn't
                    // typically include the URL in its messages, but a SocketTimeoutException
                    // chain or a debug interceptor could, and the URL contains the bot token.
                    if (cont.isActive) cont.resumeWithException(redactException(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            try {
                                cont.resume(r.body.string())
                            } catch (e: IOException) {
                                cont.resumeWithException(redactException(e))
                            }
                        }
                    }
                }
            })
            cont.invokeOnCancellation { try { cancel() } catch (_: Throwable) {} }
        }
    }
}

/** Convenience: pull msg id, chat id, sender id, text, and any inbound photo file IDs. */
data class TelegramIncomingMessage(
    val updateId: Long,
    val messageId: Long,
    val chatId: Long,
    val senderId: Long?,
    val text: String,
    val photoFileIds: List<String> = emptyList(),
    /** Non-photo attachments. Populated separately so callers can choose whether to
     *  download them (we currently always do; future surfaces might prefer a metadata-only
     *  prompt instead). */
    val attachments: List<TelegramAttachment> = emptyList(),
    /** Who wrote it ([telegramSenderName]); null when Telegram names nobody. */
    val senderName: String? = null,
    /** The album this message is one piece of (Bot API `media_group_id`); null outside an album. */
    val mediaGroupId: String? = null,
    /** The sender's @username, without the @ ([telegramUsername]); null when they have none. */
    val senderUsername: String? = null,
)

/** Kind of a non-photo inbound Telegram attachment. */
enum class AttachmentKind { DOCUMENT, AUDIO, VIDEO, VOICE, VIDEO_NOTE }

/** Metadata for a single inbound non-photo attachment. */
data class TelegramAttachment(
    val fileId: String,
    val kind: AttachmentKind,
    val originalFileName: String?,      // null for voice/video_note (Telegram auto-names them)
    val mimeType: String?,
    val sizeBytes: Long?,
    val durationSec: Int?,              // audio / video / voice / video_note only
)

/**
 * Subset of `my_chat_member` we care about: the chat the transition happened in and
 * the new status of the bot account. Everything else (the `from` actor, the old
 * status, the dates) is dropped — the bot only needs to know whether it still has
 * access to this chat.
 */
data class TelegramMyChatMember(
    val updateId: Long,
    val chatId: Long,
    val newStatus: String,
)

/** Returns the parsed my_chat_member transition if [update] is one, else null. */
fun parseMyChatMember(update: JsonObject): TelegramMyChatMember? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val mcm = update["my_chat_member"]?.jsonObject ?: return null
    val chatId = mcm["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val newStatus = mcm["new_chat_member"]?.jsonObject?.get("status")
        ?.jsonPrimitive?.contentOrNull ?: return null
    return TelegramMyChatMember(updateId, chatId, newStatus)
}

/** Inline-keyboard button tap. We use these for tool-approval prompts only. */
data class TelegramCallbackQuery(
    val updateId: Long,
    val callbackQueryId: String,
    val chatId: Long,
    val messageId: Long,
    val senderId: Long?,
    val data: String,
)

/** Returns the parsed callback_query if [update] is one, else null. */
fun parseCallbackQuery(update: JsonObject): TelegramCallbackQuery? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val cq = update["callback_query"]?.jsonObject ?: return null
    val cqId = cq["id"]?.jsonPrimitive?.contentOrNull ?: return null
    val msg = cq["message"]?.jsonObject ?: return null
    val messageId = msg["message_id"]?.jsonPrimitive?.longOrNull ?: return null
    val chatId = msg["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val senderId = cq["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull
    val data = cq["data"]?.jsonPrimitive?.contentOrNull ?: ""
    return TelegramCallbackQuery(updateId, cqId, chatId, messageId, senderId, data)
}

fun parseIncoming(update: JsonObject): TelegramIncomingMessage? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val msg = update["message"]?.jsonObject ?: return null
    val messageId = msg["message_id"]?.jsonPrimitive?.longOrNull ?: return null
    val chatId = msg["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val senderId = msg["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull

    // Telegram sends photo as an array of PhotoSize entries, ordered smallest -> largest.
    // Take the last entry (highest resolution) from a single inbound photo. An album arrives as
    // one update per piece sharing a media_group_id; the bot merges them (TelegramInboundBatcher).
    val photoFileIds = msg["photo"]?.jsonArray?.lastOrNull()?.jsonObject
        ?.get("file_id")?.jsonPrimitive?.contentOrNull?.let { listOf(it) }
        ?: emptyList()

    // Extract non-photo attachments (document, audio, video, voice, video_note).
    val attachments = buildList {
        msg["document"]?.jsonObject?.let { doc ->
            val fileId = doc["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.DOCUMENT,
                originalFileName = doc["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = doc["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = doc["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = null,
            ))
        }
        msg["audio"]?.jsonObject?.let { audio ->
            val fileId = audio["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.AUDIO,
                originalFileName = audio["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = audio["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = audio["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = audio["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["video"]?.jsonObject?.let { video ->
            val fileId = video["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO,
                originalFileName = video["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = video["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = video["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = video["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["voice"]?.jsonObject?.let { voice ->
            val fileId = voice["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VOICE,
                originalFileName = null,  // Telegram does not provide a user-visible name
                mimeType = voice["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = voice["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = voice["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["video_note"]?.jsonObject?.let { vn ->
            val fileId = vn["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO_NOTE,
                originalFileName = null,
                mimeType = "video/mp4",
                sizeBytes = vn["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = vn["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
    }

    // Captions ride alongside photos/documents/etc. Plain-text messages use the "text" field.
    val caption = msg["caption"]?.jsonPrimitive?.contentOrNull
    val plain = msg["text"]?.jsonPrimitive?.contentOrNull
    val text = caption ?: plain ?: ""

    // Drop the update only if there is nothing actionable: no text, no photos, no attachments.
    if (text.isEmpty() && photoFileIds.isEmpty() && attachments.isEmpty()) return null

    // A forward is someone else's words: marked, so the agent treats it as outside text (and a
    // forwarded "/screen" is not his command).
    val shown = forwardOriginName(msg)?.let { "[Forwarded from $it]\n$text" } ?: text
    return TelegramIncomingMessage(
        updateId, messageId, chatId, senderId, shown, photoFileIds, attachments,
        senderName = telegramSenderName(msg["from"] as? JsonObject),
        mediaGroupId = (msg["media_group_id"] as? JsonPrimitive)?.contentOrNull,
        senderUsername = telegramUsername(msg["from"] as? JsonObject),
    )
}

/** A Telegram user's username, letters, digits and underscores only; null when they have none. */
internal fun telegramUsername(user: JsonObject?): String? =
    (user?.get("username") as? JsonPrimitive)?.contentOrNull
        ?.filter { it.isLetterOrDigit() || it == '_' }
        ?.take(32)
        ?.ifEmpty { null }

/**
 * The name of the Telegram user [user] (first and last name, else the username), on one line:
 * control characters, line breaks and bidi controls become spaces. Null when it names nobody.
 */
internal fun telegramSenderName(user: JsonObject?): String? {
    fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val raw = user?.let { listOfNotNull(it.str("first_name"), it.str("last_name")).joinToString(" ").ifEmpty { null } ?: it.str("username") }
        ?: return null
    return raw.map { if (breaksForwardMarker(it)) ' ' else it }.joinToString("").trim().take(64).ifEmpty { null }
}

/**
 * Who wrote a forwarded message ([msg] is the Bot API Message), or null when it is not a forward:
 * `forward_origin` first (user, hidden_user, chat, channel; an unknown kind or a missing name is
 * "someone"), then the legacy `forward_from`, `forward_from_chat` and `forward_sender_name`. The
 * name cannot close the marker or start a new line: brackets, control characters (U+0085 among
 * them), the Unicode line and paragraph separators and the bidi controls become spaces.
 */
internal fun forwardOriginName(msg: JsonObject): String? {
    fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    fun person(user: JsonObject?): String? = user?.let {
        listOfNotNull(it.str("first_name"), it.str("last_name")).joinToString(" ").ifEmpty { null } ?: it.str("username")
    }
    val origin = msg["forward_origin"] as? JsonObject
    val name = when {
        origin != null -> when (origin.str("type")) {
            "user" -> person(origin["sender_user"] as? JsonObject)
            "hidden_user" -> origin.str("sender_user_name")
            "chat" -> (origin["sender_chat"] as? JsonObject)?.str("title")
            "channel" -> (origin["chat"] as? JsonObject)?.str("title")
            else -> null
        } ?: "someone"
        msg["forward_from"] is JsonObject -> person(msg["forward_from"] as JsonObject) ?: "someone"
        msg["forward_from_chat"] is JsonObject -> (msg["forward_from_chat"] as JsonObject).str("title") ?: "someone"
        else -> msg.str("forward_sender_name") ?: return null
    }
    return name.map { if (breaksForwardMarker(it)) ' ' else it }.joinToString("").trim().take(64)
}

private fun breaksForwardMarker(c: Char): Boolean =
    c == '[' || c == ']' || c.isISOControl() || c == '\u2028' || c == '\u2029' ||
        c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

/** Server-side long-poll wait (Telegram's maximum is 50 s; the long-poll client reads for 60). */
const val TELEGRAM_LONG_POLL_SEC = 50

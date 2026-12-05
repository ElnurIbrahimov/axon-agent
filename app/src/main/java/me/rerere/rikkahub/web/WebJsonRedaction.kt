package me.rerere.rikkahub.web

import kotlinx.serialization.json.JsonElement
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretRedaction

/**
 * Deep-copies [element], replacing the value of any object member whose key looks like a
 * credential with `***`. Delegates to [SecretRedaction] so the /api/events stream and the
 * request-log ring share ONE matcher - a leak patched in one copy but not the other is how
 * privateKey / MCP header values previously escaped.
 */
internal fun redactSecrets(element: JsonElement): JsonElement = SecretRedaction.redact(element)

/**
 * Encodes [settings] with every credential-looking field redacted — for OUTGOING web
 * payloads only (the `/api/events` settings stream). Persistence serialization
 * (`settings.json`, backups) must keep the raw values; do not reuse this there.
 */
fun redactSettingsForWeb(settings: Settings): String =
    JsonInstant.encodeToString(
        JsonElement.serializer(),
        me.rerere.rikkahub.utils.SecretRedaction.redactSettings(
            // Which chats are locked is itself private: it would point a web client at them.
            JsonInstant.encodeToJsonElement(Settings.serializer(), settings.copy(lockedChatIds = emptyList())),
        ),
    )

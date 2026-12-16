package me.rerere.rikkahub.web.routes

import kotlin.uuid.Uuid
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.data.model.isCrewMember

internal fun String?.toUuid(name: String = "id"): Uuid {
    if (this == null) throw BadRequestException("Missing $name")
    return runCatching { Uuid.parse(this) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        ?: throw BadRequestException("Invalid $name")
}

/**
 * The assistant a web list, folder or event reads: the one this browser picked ([requested], its
 * `assistantId`), or the phone's current one when it sent none. Picking an assistant in a browser
 * no longer switches the phone's. An id that names no assistant is refused, never widened.
 */
internal fun webAssistantScope(settings: Settings, requested: String?): Uuid {
    val id = requested?.trim()?.takeIf { it.isNotEmpty() } ?: return settings.assistantId
    val uuid = id.toUuid("assistantId")
    // A crew member is a hidden assistant: never a browser's list, search, folder or new-chat scope.
    if (settings.assistants.none { it.id == uuid && !it.isCrewMember() }) throw BadRequestException("Assistant not found")
    return uuid
}

/**
 * [webAssistantScope] for the events stream, which cannot answer 400 once it streams: a pick that
 * names no assistant (one deleted meanwhile) reads as none, so the stream follows the phone's, and
 * the settings event on the same stream tells the browser its pick is gone.
 */
internal fun webAssistantPickOrNull(settings: Settings, requested: String?): Uuid? {
    val id = requested?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uuid = try {
        Uuid.parse(id)
    } catch (notAnId: IllegalArgumentException) {
        return null
    }
    return uuid.takeIf { picked -> settings.assistants.any { it.id == picked && !it.isCrewMember() } }
}

/**
 * The chat model a web pick names for one chat ([Conversation.chatModelId]), checked as the
 * phone's picker would offer it: a chat model that exists, on a provider that is turned on. The
 * assistant's default is not changed.
 */
internal fun webChatModelId(settings: Settings, modelId: String): Uuid {
    val uuid = modelId.toUuid("modelId")
    val model = settings.findModelById(uuid) ?: throw NotFoundException("That model is no longer on the phone")
    if (model.type != ModelType.CHAT) throw BadRequestException("modelId must be a chat model")
    if (settings.providers.none { provider -> provider.enabled && provider.models.any { it.id == uuid } }) {
        throw ConflictException("That model's provider is turned off on the phone")
    }
    return uuid
}

/**
 * The assistant a browser's settings change names: one that exists and is not a crew member (a
 * hidden assistant, set up on the phone only). Anything else is not found, never changed.
 */
internal fun requireWebEditableAssistant(settings: Settings, assistantId: Uuid) {
    if (settings.assistants.none { it.id == assistantId && !it.isCrewMember() }) throw NotFoundException("Assistant not found")
}

/** True when the chat is incognito, live or as stored: the web treats it as absent. */
internal fun incognitoForWeb(live: Conversation?, stored: Conversation?): Boolean =
    live?.isEphemeral == true || stored?.isEphemeral == true

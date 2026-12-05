package me.rerere.rikkahub.web.routes

import kotlin.uuid.Uuid
import me.rerere.rikkahub.web.BadRequestException

internal fun String?.toUuid(name: String = "id"): Uuid {
    if (this == null) throw BadRequestException("Missing $name")
    return runCatching { Uuid.parse(this) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
        ?: throw BadRequestException("Invalid $name")
}

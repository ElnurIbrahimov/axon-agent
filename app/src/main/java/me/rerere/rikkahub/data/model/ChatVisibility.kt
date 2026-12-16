package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.room.RoomAside

/**
 * The one rule for which messages a chat hides. The phone's chat list (visibleInChat) and the web
 * companion (MessageDto.hiddenInChat) both read it, so a new kind of app-written message, or an
 * exception to the rule, is decided here and nowhere else.
 *
 * A message the app wrote itself to drive a run ([UIMessage.appOrigin]: a scheduled job's task, a
 * sub-agent's brief, a helper team's results...) stays out of view; the model still reads it.
 * Rooms: an aside's line is the one app-written message that shows (a quiet centred line).
 */
fun UIMessage.hiddenInChat(): Boolean = isAppWritten() && !RoomAside.isLine(this)

/** A user-role message the app wrote itself, not something a person sent. */
fun UIMessage.isAppWritten(): Boolean = role == MessageRole.USER && appOrigin != null

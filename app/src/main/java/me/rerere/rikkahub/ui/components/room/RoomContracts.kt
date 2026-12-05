package me.rerere.rikkahub.ui.components.room

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant

/*
 * The room UI's few touch points with the room engine's newer fields, in one place: the agent's
 * voice card (Assistant.roomVoice), its draft (room/RoomVoice.kt) and how many of a reply's
 * recalled memories were the speaker's own (room/RoomPrivateRecall.kt).
 */

/** The agent's voice card ("blunt numbers guy, sceptical, short"); blank when it has none. */
val Assistant.voiceCard: String get() = roomVoice

/** The agent with [card] as its voice card, trimmed to what a turn carries. */
fun Assistant.withVoiceCard(card: String): Assistant =
    copy(roomVoice = me.rerere.rikkahub.room.RoomVoiceCard.clean(card))

/** Drafts a voice card from the agent's own instructions; null when it could not. */
suspend fun draftVoiceCard(assistant: Assistant): String? = me.rerere.rikkahub.room.draftRoomVoice(assistant)

/** The longest voice card a turn carries. */
const val VOICE_CARD_MAX = me.rerere.rikkahub.room.RoomVoiceCard.MAX_CHARS

/** How many of [message]'s recalled memories only its speaker holds (0 when none, or unknown). */
fun roomPrivateRecallOf(message: UIMessage): Int = me.rerere.rikkahub.room.privateRecallCount(message)

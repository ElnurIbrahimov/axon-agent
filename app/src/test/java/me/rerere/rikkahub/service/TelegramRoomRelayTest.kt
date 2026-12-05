package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.room.MemberPresence
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomPresence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A room over Telegram as a real group (B6): each agent's finished reply is its own message under
 * its name, in the order the replies finished, and the members' emoji on a reply become one
 * Telegram reaction where the Bot API allows it, else one short line after the round.
 */
class TelegramRoomRelayTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno")

    private fun said(member: Uuid, text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = member)

    private val owner = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Where in Lisbon?")))

    private fun done(vararg messages: UIMessage) = MemberPresence(MemberState.DONE, messageIds = messages.map { it.id })

    // ---- one agent's message ----

    @Test
    fun `a reply starts with the agent's name in bold, then its words`() {
        val message = TelegramRoomRelay.format("Rex", "Book this week.")
        assertEquals("**Rex**\nBook this week.", message)
        assertEquals("<b>Rex</b>\nBook this week.", TelegramHtmlRenderer.render(message))
    }

    @Test
    fun `a name with markdown or HTML characters still reads as the name, in bold`() {
        val html = TelegramHtmlRenderer.render(TelegramRoomRelay.format("R_2 *D2* <b> & [x](y)", "hi"))
        assertEquals("<b>R_2 *D2* &lt;b&gt; &amp; [x](y)</b>\nhi", html)
        assertEquals("**Rex Jr**\nhi", TelegramRoomRelay.format("Rex\nJr", "hi"))
    }

    @Test
    fun `a reply that opens with a heading, a list or code keeps it`() {
        val heading = TelegramHtmlRenderer.render(TelegramRoomRelay.format("Rex", "# Plan\n- one\n- two"))
        assertTrue(heading, heading.startsWith("<b>Rex</b>"))
        assertTrue(heading, "<b>Plan</b>" in heading && "• one" in heading && "• two" in heading)
        val code = TelegramHtmlRenderer.render(TelegramRoomRelay.format("Rex", "```kotlin\nval x = 1\n```"))
        assertTrue(code, code.startsWith("<b>Rex</b>") && "<pre><code class=\"language-kotlin\">val x = 1" in code)
    }

    @Test
    fun `a long reply splits on the bot's existing limit, its name only at the start`() {
        val paragraph = "Porto in May is quieter than Lisbon and the trains are cheap. ".repeat(12).trim()
        val text = List(30) { paragraph }.joinToString("\n\n")
        val chunks = chunkForTelegram(TelegramRoomRelay.format("Rex", text), TelegramBotService.MAX_CHARS)
        assertTrue(chunks.size.toString(), chunks.size >= 3)
        assertTrue(chunks.all { it.length <= TelegramBotService.MAX_CHARS })
        assertTrue(chunks.first().startsWith("**Rex**\n"))
        assertTrue(chunks.drop(1).none { "**Rex**" in it })
    }

    // ---- which replies post, and when ----

    @Test
    fun `replies post in the order they finished, the host first, and those who passed or reacted post nothing`() {
        val host = said(axon, "Try the Memmo Alfama.")
        val repeat = said(rex, "Memmo Alfama is good.").copy(
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "duplicate", target = host.id.toString())),
        )
        val passed = RoomPass.marker(rex)
        val whisper = said(juno, "Just between us.").copy(
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "whisper")),
        )
        val junoAdds = said(juno, "It books out by May.")
        val presence = RoomPresence(
            members = mapOf(
                axon to done(host),
                rex to MemberPresence(MemberState.REACTED, messageIds = listOf(repeat.id)),
                juno to done(whisper, junoAdds),
            ),
        )
        val replies = TelegramRoomRelay.replies(listOf(owner, host, repeat, passed, whisper, junoAdds), presence, axon, names)
        val posts = TelegramRoomRelay.toPost(replies, posted = emptySet(), roundOver = false)
        assertEquals(listOf("Axon" to "Try the Memmo Alfama.", "Juno" to "It books out by May."), posts.map { it.name to it.text })
    }

    @Test
    fun `a reply still being written holds back the ones after it until it is done`() {
        val host = said(axon, "Try the Memmo Alfama, it is quiet and")
        val rexSays = said(rex, "Or the Lumiares.")
        val writing = RoomPresence(
            members = mapOf(axon to MemberPresence(MemberState.WRITING, messageIds = listOf(host.id)), rex to done(rexSays)),
        )
        val turn = listOf(owner, host, rexSays)
        assertEquals(emptyList<Any>(), TelegramRoomRelay.toPost(TelegramRoomRelay.replies(turn, writing, axon, names), emptySet(), roundOver = false))
        assertEquals("the live one is what the placeholder shows", host.id, TelegramRoomRelay.preview(TelegramRoomRelay.replies(turn, writing, axon, names), emptySet())?.id)

        val typingIn = RoomPresence(members = mapOf(axon to done(host), rex to done(rexSays)), typingIn = setOf(rexSays.id))
        assertEquals(listOf(host.id), TelegramRoomRelay.toPost(TelegramRoomRelay.replies(turn, typingIn, axon, names), emptySet(), roundOver = false).map { it.id })

        val settled = RoomPresence(members = mapOf(axon to done(host), rex to done(rexSays)))
        assertEquals(listOf(host.id, rexSays.id), TelegramRoomRelay.toPost(TelegramRoomRelay.replies(turn, settled, axon, names), emptySet(), roundOver = false).map { it.id })
    }

    @Test
    fun `a member that moved on to a new turn does not mark its new reply as done`() {
        val first = said(axon, "Try the Memmo Alfama.")
        val comeback = said(axon, "Fair point, Rex, but it is closer.")
        // The comeback was just written; the presence still lists the host's earlier reply only.
        val presence = RoomPresence(members = mapOf(axon to MemberPresence(MemberState.THINKING, messageIds = emptyList())))
        val replies = TelegramRoomRelay.replies(listOf(owner, first, comeback), presence, axon, names)
        assertEquals(emptyList<Any>(), TelegramRoomRelay.toPost(replies, setOf(first.id), roundOver = false))
    }

    @Test
    fun `a reply waiting on an approval does not hold the others back, and posts once it is done`() {
        val pending = UIMessagePart.Tool(toolCallId = "c1", toolName = "book_room", input = "{}", approvalState = ToolApprovalState.Pending)
        val host = said(axon, "Booking it.").copy(parts = listOf(UIMessagePart.Text("Booking it."), pending))
        val junoSays = said(juno, "Check the cancellation terms.")
        val parked = RoomPresence(members = mapOf(axon to MemberPresence(MemberState.NEEDS_YOU, messageIds = listOf(host.id)), juno to done(junoSays)))
        val turn = listOf(owner, host, junoSays)
        assertEquals(listOf(junoSays.id), TelegramRoomRelay.toPost(TelegramRoomRelay.replies(turn, parked, axon, names), emptySet(), roundOver = false).map { it.id })

        val booked = host.copy(parts = listOf(UIMessagePart.Text("Booked it.")))
        val after = RoomPresence(members = mapOf(axon to done(booked), juno to done(junoSays)))
        assertEquals(
            listOf(booked.id),
            TelegramRoomRelay.toPost(TelegramRoomRelay.replies(listOf(owner, booked, junoSays), after, axon, names), setOf(junoSays.id), roundOver = false).map { it.id },
        )
    }

    @Test
    fun `nothing posts twice, and at the round's end whatever is left posts, blank ones never`() {
        val host = said(axon, "Try the Memmo Alfama.")
        val rexSays = said(rex, "Or the Lumiares.")
        val thinkingOnly = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("hmm")), speakerId = juno)
        // No presence at all (an engine that does not report one): nothing is known done until the end.
        val replies = TelegramRoomRelay.replies(listOf(owner, host, thinkingOnly, rexSays), RoomPresence(), axon, names)
        assertEquals(emptyList<Any>(), TelegramRoomRelay.toPost(replies, emptySet(), roundOver = false))
        assertEquals(listOf(rexSays.id), TelegramRoomRelay.toPost(replies, setOf(host.id), roundOver = true).map { it.id })
    }

    @Test
    fun `an agent with no name posts as Agent`() {
        val host = said(axon, "Hi.")
        val replies = TelegramRoomRelay.replies(listOf(owner, host), RoomPresence(), axon, mapOf(axon to " "))
        assertEquals("Agent", replies.single().name)
    }

    // ---- reactions ----

    @Test
    fun `one shared emoji on Telegram's list is the reaction, in Telegram's own form`() {
        assertEquals("👍", TelegramRoomRelay.sharedReaction(listOf("👍", "👍🏽", "👍️")))
        assertEquals("❤", TelegramRoomRelay.sharedReaction(listOf("❤️", "❤")))
        assertEquals("❤‍🔥", TelegramRoomRelay.sharedReaction(listOf("❤️‍🔥")))
        assertEquals("🤷‍♂", TelegramRoomRelay.sharedReaction(listOf("🤷‍♂️")))
    }

    @Test
    fun `mixed emoji, one not on the list, or none give no reaction`() {
        assertNull(TelegramRoomRelay.sharedReaction(listOf("👍", "❤️")))
        assertNull("a crab is not a Telegram reaction", TelegramRoomRelay.sharedReaction(listOf("🦀")))
        assertNull(TelegramRoomRelay.sharedReaction(emptyList()))
    }

    @Test
    fun `the members' reactions on a reply, by name - an emoji, an agreement, a folded repeat, never the owner's`() {
        val host = said(axon, "Try the Memmo Alfama.").copy(
            annotations = listOf(
                UIMessageAnnotation.Reactions(
                    listOf(
                        Reaction("👍", rex.toString(), kind = "react"),
                        Reaction("❤️", "owner", kind = "ack"),
                        Reaction("👍", juno.toString(), kind = "dup", messageId = Uuid.random().toString()),
                        Reaction("🎉", "not-a-member", kind = "react"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("Rex" to "👍", "Juno" to "👍"), TelegramRoomRelay.reactionsOn(host, names))
    }

    @Test
    fun `the batched line names each member with its emoji`() {
        assertEquals("Rex 👍 · Juno ❤️", TelegramRoomRelay.batchedLine(listOf("Rex" to "👍", "Juno" to "❤️")))
    }

    @Test
    fun `one shared allowed emoji is set on the host's message, and no line is posted`() {
        val calls = mutableListOf<Pair<Long, String>>()
        val line = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(7L, listOf("Rex" to "👍", "Juno" to "👍")))) { id, emoji ->
                calls += id to emoji
                true
            }
        }
        assertEquals(listOf(7L to "👍"), calls)
        assertNull(line)
    }

    @Test
    fun `mixed or not allowed emoji give the batched line, with no reaction call`() {
        val calls = mutableListOf<Pair<Long, String>>()
        val mixed = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(7L, listOf("Rex" to "👍", "Juno" to "❤️")))) { id, emoji ->
                calls += id to emoji
                true
            }
        }
        assertEquals("Rex 👍 · Juno ❤️", mixed)
        val crab = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(7L, listOf("Rex" to "🦀")))) { id, emoji ->
                calls += id to emoji
                true
            }
        }
        assertEquals("Rex 🦀", crab)
        assertEquals(emptyList<Any>(), calls)
    }

    @Test
    fun `a failed reaction call, or a reply Telegram never took, gives the batched line`() {
        val refused = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(7L, listOf("Rex" to "👍")))) { _, _ -> false }
        }
        assertEquals("Rex 👍", refused)
        val threw = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(7L, listOf("Rex" to "👍")))) { _, _ -> error("400 REACTION_INVALID") }
        }
        assertEquals("Rex 👍", threw)
        val unsent = runBlocking {
            TelegramRoomRelay.settleReactions(listOf(TelegramRoomRelay.Target(null, listOf("Rex" to "👍")))) { _, _ -> true }
        }
        assertEquals("Rex 👍", unsent)
    }

    @Test
    fun `each reply settles on its own, and only the ones that could not be set go in the one line`() {
        val calls = mutableListOf<Pair<Long, String>>()
        val line = runBlocking {
            TelegramRoomRelay.settleReactions(
                listOf(
                    TelegramRoomRelay.Target(7L, listOf("Rex" to "👍")),
                    TelegramRoomRelay.Target(8L, emptyList()),
                    TelegramRoomRelay.Target(9L, listOf("Axon" to "👍", "Juno" to "🤔")),
                ),
            ) { id, emoji ->
                calls += id to emoji
                true
            }
        }
        assertEquals(listOf(7L to "👍"), calls)
        assertEquals("Axon 👍 · Juno 🤔", line)
    }
}

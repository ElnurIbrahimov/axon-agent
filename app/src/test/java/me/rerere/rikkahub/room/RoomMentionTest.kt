package me.rerere.rikkahub.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * audit/rooms P3 - `@name` parsing.
 *
 * The cases that matter are the ones a regex would get wrong: non-ASCII names (Kotlin's `\b` is
 * ASCII-only), a roster where one name is a prefix of another, and mentions glued to punctuation
 * or to an email-like `word@word`.
 */
class RoomMentionTest {

    private val host = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val coder = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val writer = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val writerBot = Uuid.parse("dddddddd-0000-0000-0000-000000000004")
    private val shabnam = Uuid.parse("eeeeeeee-0000-0000-0000-000000000005")

    private val members = listOf(host, coder, writer, writerBot, shabnam)
    private val names = mapOf(
        host to "Aura",
        coder to "Coder",
        writer to "Writer",
        writerBot to "Writer Bot",
        shabnam to "Şəbnəm",
    )

    private fun parse(text: String) = RoomMention.parse(text, members, names)

    @Test
    fun `a plain mention resolves to its member`() {
        assertEquals(listOf(coder), parse("@Coder have a look"))
    }

    @Test
    fun `matching is case insensitive`() {
        assertEquals(listOf(coder), parse("@cODER?"))
    }

    @Test
    fun `mention order is the text order, not the roster order`() {
        assertEquals(listOf(writer, coder), parse("@Writer then @Coder"))
    }

    @Test
    fun `a repeated mention is one wake`() {
        assertEquals(listOf(coder), parse("@Coder @Coder again"))
    }

    @Test
    fun `the longest name wins over its own prefix`() {
        // "Writer Bot" and "Writer" are both on the roster: the longer name must match first,
        // otherwise "@Writer Bot" would wake Writer and leave " Bot" as prose.
        assertEquals(listOf(writerBot), parse("@Writer Bot please"))
        assertEquals(listOf(writer), parse("@Writer please"))
    }

    @Test
    fun `non-ascii names match without a word boundary escape`() {
        // Kotlin's \b is ASCII-only; this name would never match a \b-based regex.
        assertEquals(listOf(shabnam), parse("@Şəbnəm buna bax"))
    }

    @Test
    fun `trailing punctuation does not break the mention`() {
        assertEquals(listOf(writer), parse("@Writer, take this."))
        assertEquals(listOf(writer), parse("@Writer!"))
        assertEquals(listOf(writer), parse("(@Writer)"))
    }

    @Test
    fun `a mention must start a word`() {
        // `mail@Writer` is an address, not a mention; likewise a doubled inside-word trigger.
        assertTrue(parse("mail@Writer").isEmpty())
    }

    @Test
    fun `a mention glued to more letters is not a mention`() {
        // "@WriterBot" is not a roster name and must not degrade into "@Writer" + "Bot".
        assertTrue(parse("@WriterBot hi").isEmpty())
    }

    @Test
    fun `unknown names are ignored`() {
        assertTrue(parse("@Ghost hello").isEmpty())
    }

    @Test
    fun `everyone wakes the whole roster in roster order`() {
        assertEquals(members, parse("@everyone stand up"))
        assertEquals(members, parse("@ALL stand up"))
    }

    @Test
    fun `an empty message or roster yields nothing`() {
        assertTrue(RoomMention.parse("", members, names).isEmpty())
        assertTrue(RoomMention.parse("@Coder", emptyList(), names).isEmpty())
        assertTrue(RoomMention.parse("@Coder", members, emptyMap()).isEmpty())
    }
    @Test
    fun `a cjk sentence can mention without a space before the trigger`() {
        // audit/2026-10-29 3.3 - CJK prose has no word separators, so the character before `@`
        // is a letter. The old boundary rule read every such mention as "inside a word" and
        // dropped it; `请问@助手 你说` woke nobody.
        val helper = Uuid.parse("11111111-0000-0000-0000-000000000011")
        val zhMembers = listOf(host, helper)
        val zhNames = mapOf(host to "Aura", helper to "助手")

        assertEquals(listOf(helper), RoomMention.parse("请问@助手 你说", zhMembers, zhNames))
        assertEquals(listOf(helper), RoomMention.parse("我想问@助手，这样可以吗", zhMembers, zhNames))
        assertEquals(listOf(helper), RoomMention.parse("@助手 你好", zhMembers, zhNames))
        // A Latin letter before the trigger is still an address, not a mention.
        assertTrue(RoomMention.parse("mail@助手", zhMembers, zhNames).isEmpty())
    }

    @Test
    fun `a cjk name glued to more ideographs is still not a mention`() {
        val helper = Uuid.parse("11111111-0000-0000-0000-000000000011")
        val zhMembers = listOf(host, helper)
        val zhNames = mapOf(host to "Aura", helper to "助手")
        // Same rule as `@WriterBot`: an unknown longer token must not degrade into a known name.
        assertTrue(RoomMention.parse("@助手你好", zhMembers, zhNames).isEmpty())
    }

}

package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * A room transcript as an earlier build stored it, annotations and all: a lead's answer with a
 * chime-in that added and one that pushed back, the lead's comeback that changed its mind, a
 * thumbs-up, "Hear Vera out", a member who passed, a whisper, a swipe-reply, a failed call and a
 * near-copy folded under the reply it repeats. Read back today it must give each member the same
 * request it gave then, and the same marks on screen: who passed or failed, the whisper, the
 * dissent, the changed minds and who agreed with whom.
 */
class RoomOldTranscriptTest {

    private val marianne = "aaaaaaaa-0000-0000-0000-000000000001"
    private val rex = "bbbbbbbb-0000-0000-0000-000000000002"
    private val vera = "cccccccc-0000-0000-0000-000000000003"
    private val juno = "dddddddd-0000-0000-0000-000000000004"

    private val u1 = "10000000-0000-0000-0000-000000000001"
    private val a1 = "10000000-0000-0000-0000-000000000002"
    private val a2 = "10000000-0000-0000-0000-000000000003"
    private val a3 = "10000000-0000-0000-0000-000000000004"
    private val a4 = "10000000-0000-0000-0000-000000000005"
    private val u2 = "10000000-0000-0000-0000-000000000006"
    private val a5 = "10000000-0000-0000-0000-000000000007"
    private val passed = "10000000-0000-0000-0000-000000000008"
    private val a6 = "10000000-0000-0000-0000-000000000009"
    private val u3 = "10000000-0000-0000-0000-000000000010"
    private val a7 = "10000000-0000-0000-0000-000000000011"
    private val u4 = "10000000-0000-0000-0000-000000000012"
    private val a8 = "10000000-0000-0000-0000-000000000013"
    private val failed = "10000000-0000-0000-0000-000000000014"
    private val a9 = "10000000-0000-0000-0000-000000000015"

    /** The stored rows, one message a line. u4 carries a mark a later build wrote; it is skipped. */
    private val stored = """
        [
        {"id":"$u1","role":"user","parts":[{"type":"text","text":"Where should we stay in Lisbon?"}],"createdAt":"2026-11-25T10:00:00"},
        {"id":"$a1","role":"assistant","parts":[{"type":"text","text":"Alfama, for the views."}],"annotations":[{"type":"room_turn","reason":"host"},{"type":"reactions","items":[{"emoji":"👍","from":"$juno","kind":"agree"}]}],"createdAt":"2026-11-25T10:00:05","speakerId":"$marianne"},
        {"id":"$a2","role":"assistant","parts":[{"type":"text","text":"Alfama works, but book early: it fills up by May."}],"annotations":[{"type":"room_turn","reason":"chime","addressedBy":"$marianne","stance":"add","gist":"book early"}],"createdAt":"2026-11-25T10:00:09","speakerId":"$rex"},
        {"id":"$a3","role":"assistant","parts":[{"type":"text","text":"Baixa is flatter and closer to the trams."}],"annotations":[{"type":"room_turn","reason":"chime","addressedBy":"$marianne","stance":"push_back","gist":"Baixa is flatter"}],"createdAt":"2026-11-25T10:00:12","speakerId":"$vera"},
        {"id":"$a4","role":"assistant","parts":[{"type":"text","text":"Fair point. Baixa, then."}],"annotations":[{"type":"room_turn","reason":"comeback","addressedBy":"$vera","changedFrom":"Alfama for the views"}],"createdAt":"2026-11-25T10:00:20","speakerId":"$marianne"},
        {"id":"$u2","role":"user","parts":[{"type":"text","text":"Hear Vera out."}],"annotations":[{"type":"room_turn","reason":"hear_out","addressedBy":"$vera"}],"createdAt":"2026-11-25T10:05:00"},
        {"id":"$a5","role":"assistant","parts":[{"type":"text","text":"Baixa has the trams and flat streets; Alfama is all stairs."}],"annotations":[{"type":"room_turn","reason":"hear_out"},{"type":"reactions","items":[{"emoji":"👍","from":"$rex","kind":"react"}]}],"createdAt":"2026-11-25T10:05:10","speakerId":"$vera"},
        {"id":"$passed","role":"assistant","parts":[],"createdAt":"2026-11-25T10:05:14","speakerId":"$juno","stopReason":"room_passed"},
        {"id":"$a6","role":"assistant","parts":[{"type":"text","text":"Agreed, Baixa."}],"annotations":[{"type":"room_turn","reason":"hear_out_reply","addressedBy":"$vera"}],"createdAt":"2026-11-25T10:05:18","speakerId":"$marianne"},
        {"id":"$u3","role":"user","parts":[{"type":"text","text":"psst, can you book it?"}],"annotations":[{"type":"room_turn","reason":"whisper","addressedBy":"$rex"}],"createdAt":"2026-11-25T10:10:00"},
        {"id":"$a7","role":"assistant","parts":[{"type":"text","text":"Booked for Friday."}],"annotations":[{"type":"room_turn","reason":"whisper"}],"createdAt":"2026-11-25T10:10:06","speakerId":"$rex"},
        {"id":"$u4","role":"user","parts":[{"type":"text","text":"Which hotel there?"}],"annotations":[{"type":"room_turn","reason":"reply","addressedBy":"$vera","target":"$a3"},{"type":"a_mark_from_a_later_build","weight":3}],"createdAt":"2026-11-25T10:15:00"},
        {"id":"$a8","role":"assistant","parts":[{"type":"text","text":"The Lumiares."}],"annotations":[{"type":"room_turn","reason":"reply"},{"type":"reactions","items":[{"emoji":"👍","from":"$juno","kind":"dup","messageId":"$a9"}]}],"createdAt":"2026-11-25T10:15:07","speakerId":"$vera"},
        {"id":"$failed","role":"assistant","parts":[],"annotations":[],"createdAt":"2026-11-25T10:15:09","speakerId":"$marianne","stopReason":"room_failed"},
        {"id":"$a9","role":"assistant","parts":[{"type":"text","text":"The Lumiares, I'd say."}],"annotations":[{"type":"room_turn","reason":"duplicate","target":"$a8","blind":true}],"createdAt":"2026-11-25T10:15:12","speakerId":"$juno"}
        ]
    """.trimIndent()

    private val names = mapOf(
        id(marianne) to "Marianne",
        id(rex) to "Rex",
        id(vera) to "Vera",
        id(juno) to "Juno",
    )

    private fun id(raw: String) = Uuid.parse(raw)

    private fun messages(): List<UIMessage> = JsonInstant.decodeFromString<List<UIMessage>>(stored)

    private fun projectedFor(member: String): List<Pair<MessageRole, String>> =
        RoomProjection.project(messages(), selfId = id(member), hostId = id(marianne), names = names, ownerName = "Sam")
            .map { it.role to it.toText() }

    @Test
    fun `the stored rows read back whole, and a mark from a later build is skipped`() {
        val messages = messages()

        assertEquals(15, messages.size)
        assertEquals(
            listOf(UIMessageAnnotation.RoomTurn(reason = "reply", addressedBy = vera, target = a3)),
            messages.single { it.id == id(u4) }.annotations,
        )
        // Written again, they read back the same.
        assertEquals(messages, JsonInstant.decodeFromString<List<UIMessage>>(JsonInstant.encodeToString(messages)))
    }

    @Test
    fun `a member reads the old room from its own seat as it did then`() {
        assertEquals(
            listOf(
                MessageRole.USER to "<msg from=\"Sam\">\nWhere should we stay in Lisbon?\n</msg>\n",
                MessageRole.USER to "<msg from=\"Marianne\">\nAlfama, for the views.\n</msg>\n(Juno agreed)\n",
                MessageRole.USER to "<msg from=\"Rex\">\nAlfama works, but book early: it fills up by May.\n</msg>\n",
                MessageRole.ASSISTANT to "Baixa is flatter and closer to the trams.",
                MessageRole.USER to "<msg from=\"Marianne\">\nFair point. Baixa, then.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Sam\">\nHear Vera out.\n</msg>\n",
                MessageRole.ASSISTANT to "Baixa has the trams and flat streets; Alfama is all stairs.",
                MessageRole.USER to "(on your message above: Rex reacted 👍)\n",
                MessageRole.USER to "(Juno passed)\n",
                MessageRole.USER to "<msg from=\"Marianne\">\nAgreed, Baixa.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Sam\" reply-to=\"Vera\" quote=\"Baixa is flatter and closer to the trams.\">\nWhich hotel there?\n</msg>\n",
                MessageRole.ASSISTANT to "The Lumiares.",
                MessageRole.USER to "(on your message above: Juno agreed)\n",
            ),
            projectedFor(vera),
        )
    }

    @Test
    fun `the member he whispered to reads the whisper, nobody else does`() {
        assertEquals(
            listOf(
                MessageRole.USER to "<msg from=\"Sam\">\nWhere should we stay in Lisbon?\n</msg>\n",
                MessageRole.USER to "<msg from=\"Marianne\">\nAlfama, for the views.\n</msg>\n(Juno agreed)\n",
                MessageRole.ASSISTANT to "Alfama works, but book early: it fills up by May.",
                MessageRole.USER to "<msg from=\"Vera\">\nBaixa is flatter and closer to the trams.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Marianne\">\nFair point. Baixa, then.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Sam\">\nHear Vera out.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Vera\">\nBaixa has the trams and flat streets; Alfama is all stairs.\n</msg>\n(you reacted 👍)\n",
                MessageRole.USER to "(Juno passed)\n",
                MessageRole.USER to "<msg from=\"Marianne\">\nAgreed, Baixa.\n</msg>\n",
                MessageRole.USER to "<msg from=\"Sam\" private=\"true\">\npsst, can you book it?\n</msg>\n",
                MessageRole.ASSISTANT to "Booked for Friday.",
                MessageRole.USER to "<msg from=\"Sam\" reply-to=\"Vera\" quote=\"Baixa is flatter and closer to the trams.\">\nWhich hotel there?\n</msg>\n",
                MessageRole.USER to "<msg from=\"Vera\">\nThe Lumiares.\n</msg>\n(Juno agreed)\n",
            ),
            projectedFor(rex),
        )
        assertFalse(projectedFor(vera).any { (_, text) -> text.contains("psst") || text.contains("Booked for Friday") })
    }

    @Test
    fun `a plain chat turn is never touched`() {
        val messages = messages()
        assertSame(messages, RoomProjection.project(messages, selfId = null, hostId = id(marianne), names = names))
    }

    @Test
    fun `the pass, the failure, the whisper and the hearing show as they did`() {
        val byId = messages().associateBy { it.id }

        assertTrue(RoomPass.isMarker(byId.getValue(id(passed))))
        assertFalse(RoomPass.isFailure(byId.getValue(id(passed))))
        assertTrue(RoomPass.isFailure(byId.getValue(id(failed))))
        assertTrue(RoomPass.isDropped(byId.getValue(id(failed))))
        assertEquals(id(rex), RoomProjection.whisperFor(byId.getValue(id(u3)), id(marianne)))
        assertEquals(id(rex), RoomProjection.whisperFor(byId.getValue(id(a7)), id(marianne)))
        assertEquals(id(vera), RoomProjection.hearOutFor(byId.getValue(id(u2))))
        assertTrue("the hearing is not offered again in its own round", RoomDissent.heardOut(byId.getValue(id(u2)), id(vera)))
    }

    @Test
    fun `the lone dissent is still marked on the reply that pushed back`() {
        assertEquals(mapOf(id(a3) to id(vera)), RoomDissent.marks(messages(), id(marianne), standing = null, names = names))
    }

    @Test
    fun `both changed minds are still marked`() {
        assertEquals(
            mapOf(
                // The lead's comeback said it changed its mind; its first answer is what it was.
                id(a4) to RoomMindChange.Mark(
                    messageId = id(a4),
                    member = id(marianne),
                    was = "Alfama for the views",
                    firstId = id(a1),
                    newId = id(a4),
                    agreedWith = null,
                    anchorId = id(u1),
                    heardOut = false,
                ),
                // Rex's thumbs-up on Vera's case: his earlier line is the one marked.
                id(a2) to RoomMindChange.Mark(
                    messageId = id(a2),
                    member = id(rex),
                    was = "book early",
                    firstId = id(a2),
                    newId = null,
                    agreedWith = id(a5),
                    anchorId = id(u2),
                    heardOut = true,
                ),
            ),
            RoomMindChange.marks(messages(), id(marianne)),
        )
    }

    @Test
    fun `who agreed with whom, and how, reads the same`() {
        val agreements = RoomIndependence.agreements(
            messages(),
            id(marianne),
            claims = emptyList<RoomClaimEntity>(),
            links = { emptyList() },
        )

        assertEquals(
            mapOf(
                "$a1|$juno" to RoomAgreement(id(a1), from = id(juno), with = id(marianne), kind = RoomAgreementKind.AFTER_READING),
                "$a5|$rex" to RoomAgreement(id(a5), from = id(rex), with = id(vera), kind = RoomAgreementKind.AFTER_READING),
                // The folded near-copy was written without reading the reply it repeats.
                "$a8|$juno" to RoomAgreement(id(a8), from = id(juno), with = id(vera), kind = RoomAgreementKind.INDEPENDENTLY),
            ),
            agreements,
        )
    }
}

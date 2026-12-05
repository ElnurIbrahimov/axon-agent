package me.rerere.rikkahub.room

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.Reaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withReaction
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.ui.components.message.collectToolCitationSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C1 - agreement you can trust: each "Rex agrees" says how the agreement came about (same source,
 * after reading the other, or independently), and the round's line says how many agree, on how
 * many model makers and how many sources. No model call: all of it is read from the transcript,
 * the claims list and each member's model.
 */
class RoomIndependenceTest {

    private val axon = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
    private val rex = Uuid.parse("bbbbbbbb-0000-0000-0000-000000000002")
    private val juno = Uuid.parse("cccccccc-0000-0000-0000-000000000003")
    private val vera = Uuid.parse("dddddddd-0000-0000-0000-000000000004")

    private fun at(minute: Int, second: Int = 0) = LocalDateTime(2026, 11, 26, 10, minute, second)

    private fun owner(text: String, minute: Int = 0) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)), createdAt = at(minute))

    private fun said(
        member: Uuid,
        text: String,
        reason: String? = null,
        start: LocalDateTime = at(0, 1),
        end: LocalDateTime? = at(0, 2),
        extra: List<UIMessagePart> = emptyList(),
        annotations: List<UIMessageAnnotation> = emptyList(),
    ) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)) + extra,
        speakerId = member,
        createdAt = start,
        finishedAt = end,
        annotations = listOfNotNull(reason?.let { UIMessageAnnotation.RoomTurn(reason = it) }) + annotations,
    )

    /** A reply folded as a near-copy of [target]: its turn as the fold records it. */
    private fun copyOf(member: Uuid, target: UIMessage, blind: Boolean?, start: LocalDateTime, end: LocalDateTime? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("Same as above.")),
        speakerId = member,
        createdAt = start,
        finishedAt = end ?: start,
        annotations = listOf(UIMessageAnnotation.RoomTurn(reason = "duplicate", target = target.id.toString(), blind = blind)),
    )

    private fun UIMessage.agreedBy(from: Uuid, kind: String, copy: UIMessage? = null, emoji: String = RoomCommit.AGREE_EMOJI) =
        copy(annotations = annotations.withReaction(Reaction(emoji, from.toString(), kind = kind, messageId = copy?.id?.toString())))

    private fun search(vararg urls: String) = UIMessagePart.Tool(
        toolCallId = "c-${urls.hashCode()}",
        toolName = "search_web",
        input = "{}",
        output = listOf(
            UIMessagePart.Text(
                urls.mapIndexed { i, url -> """{"id":"w$i","url":"$url"}""" }.joinToString(",", prefix = """{"items":[""", postfix = "]}"),
            ),
        ),
    )

    private fun claim(member: Uuid, source: String?, atMs: Long) = RoomClaimEntity(
        id = Uuid.random().toString(),
        conversationId = "c",
        kind = RoomClaimEntity.KIND_CLAIM,
        text = "a claim",
        author = member.toString(),
        source = source,
        status = RoomClaimEntity.Status.STATED.wire,
        createdAtMs = atMs,
        updatedAtMs = atMs,
    )

    private fun ms(time: LocalDateTime) = time.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

    /** The links a reply's search results carry, as the chat reads them. */
    private fun links(message: UIMessage) = collectToolCitationSources(message.parts).map { it.url }

    private fun kindOf(messages: List<UIMessage>, target: UIMessage, from: Uuid, claims: List<RoomClaimEntity> = emptyList()) =
        RoomIndependence.agreements(messages, hostId = axon, claims = claims, links = ::links)[RoomIndependence.key(target.id, from.toString())]?.kind

    // ---- the classification: precedence and mixed cases ----

    @Test
    fun `same source wins when every one of the agreer's sources is the other's`() {
        val a = setOf("example.com/a")
        val b = setOf("example.com/a", "example.com/b")
        assertEquals(RoomAgreementKind.SAME_SOURCE, RoomIndependence.classify(a, b, saw = true))
        assertEquals("before independently too", RoomAgreementKind.SAME_SOURCE, RoomIndependence.classify(a, b, saw = false))
        assertEquals("even when it is not known how it wrote", RoomAgreementKind.SAME_SOURCE, RoomIndependence.classify(a, b, saw = null))
    }

    @Test
    fun `an own source or a missing one is not the same source`() {
        // One source of its own: it brought something the other did not.
        assertEquals(
            RoomAgreementKind.AFTER_READING,
            RoomIndependence.classify(setOf("example.com/a", "other.org/x"), setOf("example.com/a"), saw = true),
        )
        // Only the other cites anything.
        assertEquals(RoomAgreementKind.INDEPENDENTLY, RoomIndependence.classify(emptySet(), setOf("example.com/a"), saw = false))
        // Only the agreer cites anything.
        assertEquals(RoomAgreementKind.AFTER_READING, RoomIndependence.classify(setOf("example.com/a"), emptySet(), saw = true))
        // Neither.
        assertEquals(RoomAgreementKind.INDEPENDENTLY, RoomIndependence.classify(emptySet(), emptySet(), saw = false))
        assertNull("not known how it wrote: no word", RoomIndependence.classify(emptySet(), emptySet(), saw = null))
    }

    // ---- read from a transcript ----

    @Test
    fun `a blind draft folded under another reads independently`() {
        val ask = owner("Gabala or Sheki?")
        val answer = said(axon, "Gabala: closer and cheaper.", reason = "wave")
        val copy = copyOf(rex, answer, blind = true, start = at(0, 1))
        val shown = answer.agreedBy(rex, "dup", copy)
        assertEquals(RoomAgreementKind.INDEPENDENTLY, kindOf(listOf(ask, shown, copy), shown, rex))
    }

    @Test
    fun `a chime-in folded under the lead it read reads after reading`() {
        val ask = owner("Gabala or Sheki?")
        val lead = said(axon, "Gabala: closer and cheaper.", reason = "host", start = at(0, 1), end = at(0, 10))
        val copy = copyOf(rex, lead, blind = false, start = at(0, 12))
        val shown = lead.agreedBy(rex, "dup", copy)
        assertEquals(RoomAgreementKind.AFTER_READING, kindOf(listOf(ask, shown, copy), shown, rex))
    }

    @Test
    fun `whether a fold read the reply it repeats is what its request carried`() {
        val ask = owner("Gabala or Sheki?")
        val lead = said(axon, "Gabala.", reason = "host")
        val rexSays = said(rex, "Gabala, and book early.", reason = "chime")
        fun turn(kind: RoomMemberTurn.Kind, writing: Set<Uuid> = emptySet()) = RoomMemberTurn(
            member = juno,
            wake = RoomWake(juno, isLast = false, reason = WakeReason.CHIME, addressedBy = axon),
            kind = kind,
            anchorId = ask.id,
            excludedNow = { writing },
            write = {},
        )
        // Juno and Rex began together, reading Axon: Rex was still writing, so Juno never read him.
        val together = turn(RoomMemberTurn.Kind.HOP, writing = setOf(rexSays.id)).apply { shapeInput(listOf(ask, lead, rexSays)) }
        assertTrue(together.read(lead.id))
        assertFalse(together.read(rexSays.id))
        // A hand-off that began after Rex was on screen read him.
        assertTrue(turn(RoomMemberTurn.Kind.HOP).apply { shapeInput(listOf(ask, lead, rexSays)) }.read(rexSays.id))
        // A blind draft reads nothing of the round.
        assertFalse(turn(RoomMemberTurn.Kind.WAVE).apply { shapeInput(listOf(ask, lead, rexSays)) }.read(lead.id))

        // On the transcript the fold's own record decides, not the messages' times.
        val copy = copyOf(juno, rexSays, blind = true, start = at(0, 40))
        val shown = rexSays.agreedBy(juno, "dup", copy)
        assertEquals(RoomAgreementKind.INDEPENDENTLY, kindOf(listOf(ask, shown, copy), shown, juno))
    }

    @Test
    fun `a thumbs-up and an agree-only answer read after reading`() {
        val ask = owner("Is the plan sound?")
        val answer = said(axon, "Yes, ship it.", reason = "host")
            .agreedBy(rex, "react")
            .agreedBy(juno, "agree")
        val messages = listOf(ask, answer)
        assertEquals(RoomAgreementKind.AFTER_READING, kindOf(messages, answer, rex))
        assertEquals(RoomAgreementKind.AFTER_READING, kindOf(messages, answer, juno))
    }

    @Test
    fun `an emoji that is not a thumbs-up and his own heart are not agreement`() {
        val ask = owner("Is the plan sound?")
        val answer = said(axon, "Yes, ship it.", reason = "host").agreedBy(rex, "react", emoji = "😂").let {
            it.copy(annotations = it.annotations.withReaction(Reaction("❤️", "owner", kind = "ack")))
        }
        assertTrue(RoomIndependence.agreements(listOf(ask, answer), axon, emptyList(), ::links).isEmpty())
    }

    @Test
    fun `one web page said twice is the same source, whoever read whom`() {
        val ask = owner("Is the Memmo quiet?")
        val lead = said(
            axon, "Yes, double glazing.", reason = "host", start = at(0, 1), end = at(0, 10),
            extra = listOf(search("https://www.memmo.pt/alfama/", "https://tripadvisor.com/memmo")),
        )
        // Rex's fold carries the provider's own citation of the same page (different spelling of the url).
        val copy = copyOf(rex, lead, blind = true, start = at(0, 1)).let {
            it.copy(annotations = it.annotations + UIMessageAnnotation.UrlCitation("Memmo", "https://memmo.pt/alfama#rooms"))
        }
        val shown = lead.agreedBy(rex, "dup", copy)
        assertEquals(RoomAgreementKind.SAME_SOURCE, kindOf(listOf(ask, shown, copy), shown, rex))
    }

    @Test
    fun `a claim's source counts for its author in the round it was stated`() {
        val ask = owner("Is the Memmo quiet?", minute = 0)
        val lead = said(axon, "Yes.", reason = "host", start = at(0, 1), end = at(0, 10))
        val shown = lead.agreedBy(rex, "react")
        val next = owner("And Porto?", minute = 5)
        val claims = listOf(
            claim(axon, "https://memmo.pt/alfama", ms(at(0, 5))),
            claim(rex, "memmo.pt/alfama/", ms(at(0, 20))),
            // Stated in a later round: not this round's.
            claim(rex, "https://other.org/x", ms(at(6))),
        )
        assertEquals(RoomAgreementKind.SAME_SOURCE, kindOf(listOf(ask, shown, next), shown, rex, claims))
        assertEquals(
            setOf("memmo.pt/alfama"),
            RoomIndependence.roundSources(listOf(ask, shown, next), ask.id, axon, claims, ::links)[rex],
        )
    }

    @Test
    fun `a fold written before the field existed gets no word`() {
        val ask = owner("Gabala or Sheki?")
        val answer = said(axon, "Gabala.", reason = "wave")
        val copy = copyOf(rex, answer, blind = null, start = at(0, 1))
        val shown = answer.agreedBy(rex, "dup", copy)
        assertNull(kindOf(listOf(ask, shown, copy), shown, rex))
    }

    @Test
    fun `sources read the same however the url is written`() {
        assertEquals("example.com/a", RoomIndependence.sourceKey("https://www.Example.com/a/"))
        assertEquals("example.com/a", RoomIndependence.sourceKey("http://example.com/a#top"))
        assertEquals("example.com/a?id=2", RoomIndependence.sourceKey("example.com/a?id=2"))
        assertEquals("the city's 2025 budget", RoomIndependence.sourceKey("  The city's  2025 budget "))
        assertNull(RoomIndependence.sourceKey("   "))
    }

    // ---- the round line ----

    private val lineWords = RoomRoundLine.Words(
        agree = { "$it agree" },
        makers = { if (it == 1) "1 maker" else "$it makers" },
        sources = { "$it sources" },
        oneSource = "1 source between them",
        dissents = { "$it dissents" },
    )
    private val names = mapOf(axon to "Axon", rex to "Rex", juno to "Juno", vera to "Vera")
    private val makers = mapOf(axon to "anthropic", rex to "openai", juno to "google", vera to "anthropic")

    private fun line(agreeing: List<Uuid>, sources: Map<Uuid, Set<String>>, dissenter: Uuid? = null) =
        RoomRoundLine.of(agreeing, dissenter, makerOf = makers::get, sourcesOf = { sources[it].orEmpty() })

    @Test
    fun `with no sources the line says who agrees and on how many makers`() {
        val line = line(listOf(rex, juno, axon), emptyMap())!!
        assertEquals("3 agree · 3 makers", line.text(lineWords, names::get))
        assertFalse(line.oneSource)
    }

    @Test
    fun `one source between them is said so, in amber`() {
        val line = line(listOf(rex, juno, axon), mapOf(axon to setOf("memmo.pt/alfama"), rex to setOf("memmo.pt/alfama")))!!
        assertEquals("3 agree · 1 source between them", line.text(lineWords, names::get))
        assertTrue(line.oneSource)
    }

    @Test
    fun `many sources and makers are counted once each`() {
        val line = line(
            listOf(vera, axon),
            mapOf(axon to setOf("a.com/1", "b.com/2"), vera to setOf("b.com/2", "c.com/3", "d.com/4")),
        )!!
        assertEquals("2 agree · 1 maker · 4 sources", line.text(lineWords, names::get))
        assertFalse(line.oneSource)
    }

    @Test
    fun `with a lone dissent the line names it instead`() {
        val line = line(listOf(juno, axon), mapOf(axon to setOf("a.com/1")), dissenter = vera)!!
        assertEquals("2 agree · Vera dissents", line.text(lineWords, names::get))
        assertFalse("a dissent is not the one-source warning", line.oneSource)
    }

    @Test
    fun `fewer than two who agree have no line`() {
        assertNull(line(listOf(axon), emptyMap()))
        assertNull(line(emptyList(), emptyMap(), dissenter = vera))
    }

    @Test
    fun `an unknown model is not a maker`() {
        val line = RoomRoundLine.of(listOf(rex, juno), null, makerOf = { null }, sourcesOf = { emptySet() })!!
        assertEquals("2 agree", line.text(lineWords, names::get))
    }

    @Test
    fun `only what a member wrote this round names its maker`() {
        // Axon answered on Claude; Rex and Juno only gave a thumbs-up from the call after the lead.
        val claude = Uuid.random()
        val ask = owner("Is the Memmo quiet?")
        val lead = said(axon, "Yes.", reason = "host").copy(modelId = claude).agreedBy(rex, "react").agreedBy(juno, "react")
        val round = listOf(lead)
        val makerOf = RoomIndependence.writtenMaker(round, hostId = axon) { id -> if (id == claude) "anthropic" else "openai" }
        assertEquals("anthropic", makerOf(axon))
        assertNull("a reaction is not a written message", makerOf(rex))
        val line = RoomRoundLine.of(listOf(rex, juno, axon), null, makerOf, sourcesOf = { emptySet() })!!
        assertEquals("3 agree · 1 maker", line.text(lineWords, names::get))

        // A folded near-copy is written: its model counts.
        val gpt = Uuid.random()
        val copy = copyOf(rex, lead, blind = true, start = at(0, 3)).copy(modelId = gpt)
        assertEquals("openai", RoomIndependence.writtenMaker(listOf(lead, copy), axon) { id -> if (id == claude) "anthropic" else "openai" }(rex))
        assertEquals(
            "nobody wrote with a known model: no makers part",
            "2 agree",
            RoomRoundLine.of(listOf(rex, axon), null, RoomIndependence.writtenMaker(round, axon) { null }, { emptySet() })!!.text(lineWords, names::get),
        )
    }

    @Test
    fun `the cache reads only the round that changed, and answers as a full read does`() {
        val first = owner("Gabala or Sheki?", minute = 0)
        val gabala = said(axon, "Gabala.", reason = "host").agreedBy(rex, "react")
        val second = owner("And where to eat?", minute = 5)
        val dinner = said(axon, "Taberna.", reason = "host", start = at(5, 1), end = at(5, 2)).agreedBy(juno, "agree")
        val cache = RoomAgreementCache()

        val before = listOf(first, gabala, second)
        assertEquals(RoomIndependence.agreements(before, axon, emptyList(), ::links), cache.agreements(before, axon, emptyList(), ::links))
        val read = cache.roundsRead
        val after = before + dinner
        assertEquals(RoomIndependence.agreements(after, axon, emptyList(), ::links), cache.agreements(after, axon, emptyList(), ::links))
        assertEquals("only the round that grew is read again", read + 1, cache.roundsRead)
        cache.agreements(after, axon, emptyList(), ::links)
        assertEquals("nothing changed, nothing read", read + 1, cache.roundsRead)
        cache.agreements(after, axon, listOf(claim(rex, "a.com/1", ms(at(0, 30)))), ::links)
        assertEquals("new claims: every round read again", read + 3, cache.roundsRead)
    }
}

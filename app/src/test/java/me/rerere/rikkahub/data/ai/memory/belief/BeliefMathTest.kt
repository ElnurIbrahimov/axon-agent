package me.rerere.rikkahub.data.ai.memory.belief

import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Plan 1.4 - starting confidence by provenance, his hedges in three languages, and evidence in log-odds. */
class BeliefMathTest {

    private val weak = Hedge("I think", HedgeStrength.WEAK)
    private val strong = Hedge("maybe", HedgeStrength.STRONG)

    private fun conf0(source: BeliefSource, hedge: Hedge? = null, compaction: Boolean = false, toolSaid: Boolean = false) =
        BeliefMath.conf0(Provenance(source, viaCompaction = compaction, toolSaid = toolSaid), hedge)

    private fun evidence(polarity: Int, weight: Double, channel: String = EvidenceChannel.SAID, key: String = "k$polarity$weight") =
        MemoryEvidenceEntity(memoryId = 1, polarity = polarity, channel = channel, independenceKey = key, weight = weight, atMs = 0L)

    @Test
    fun `starting confidence follows the provenance table`() {
        assertEquals(0.95, conf0(BeliefSource.OWNER), EPS)
        assertEquals(0.95, conf0(BeliefSource.OWNER, strong), EPS)
        assertEquals(0.85, conf0(BeliefSource.SAID), EPS)
        assertEquals(0.60, conf0(BeliefSource.SAID, weak), EPS)
        assertEquals(0.40, conf0(BeliefSource.SAID, strong), EPS)
        assertEquals(0.75, conf0(BeliefSource.SAID, compaction = true), EPS)
        assertEquals(0.50, conf0(BeliefSource.SAID, weak, compaction = true), EPS)
        assertEquals(0.30, conf0(BeliefSource.SAID, strong, compaction = true), EPS)
        assertEquals(0.70, conf0(BeliefSource.ADVICE), EPS)
        assertEquals(0.85, conf0(BeliefSource.SEEN, toolSaid = true), EPS)
        assertEquals(0.40, conf0(BeliefSource.SEEN, strong, toolSaid = true), EPS)
        assertEquals(0.80, conf0(BeliefSource.SEEN), EPS)
        assertEquals(0.50, conf0(BeliefSource.INFERRED), EPS)
        assertEquals(0.70, conf0(BeliefSource.DID), EPS)
    }

    @Test
    fun `English hedges are found and kept verbatim`() {
        assertEquals(Hedge("Maybe", HedgeStrength.STRONG), BeliefMath.hedgeOf("Maybe I'll move to Berlin in March"))
        assertEquals(Hedge("might", HedgeStrength.STRONG), BeliefMath.hedgeOf("User might change jobs"))
        assertEquals(Hedge("perhaps", HedgeStrength.STRONG), BeliefMath.hedgeOf("It is perhaps Tuesday"))
        assertEquals(Hedge("Possibly", HedgeStrength.STRONG), BeliefMath.hedgeOf("Possibly allergic to nuts"))
        assertEquals(Hedge("not   sure", HedgeStrength.STRONG), BeliefMath.hedgeOf("I'm not   sure about the date"))
        assertEquals(Hedge("I think", HedgeStrength.WEAK), BeliefMath.hedgeOf("I think the meeting is on Tuesday"))
        assertEquals(Hedge("Probably", HedgeStrength.WEAK), BeliefMath.hedgeOf("Probably Tuesday"))
        assertEquals(Hedge("likely", HedgeStrength.WEAK), BeliefMath.hedgeOf("He will likely come"))
        assertEquals(Hedge("I guess", HedgeStrength.WEAK), BeliefMath.hedgeOf("I guess she is 30"))
    }

    @Test
    fun `Russian hedges are found and kept verbatim`() {
        assertEquals(Hedge("Возможно", HedgeStrength.STRONG), BeliefMath.hedgeOf("Возможно, я перееду в Берлин"))
        assertEquals(Hedge("Может быть", HedgeStrength.STRONG), BeliefMath.hedgeOf("Может быть в марте"))
        assertEquals(Hedge("не уверен", HedgeStrength.STRONG), BeliefMath.hedgeOf("Я не уверен насчёт даты"))
        assertEquals(Hedge("Наверное", HedgeStrength.WEAK), BeliefMath.hedgeOf("Наверное, во вторник"))
        assertEquals(Hedge("кажется", HedgeStrength.WEAK), BeliefMath.hedgeOf("Мне кажется, он прав"))
        assertEquals(Hedge("думаю", HedgeStrength.WEAK), BeliefMath.hedgeOf("Я думаю, это вторник"))
        assertEquals(Hedge("вроде", HedgeStrength.WEAK), BeliefMath.hedgeOf("Он вроде врач"))
    }

    @Test
    fun `Azerbaijani hedges are found with or without the special letters`() {
        assertEquals(Hedge("Bəlkə", HedgeStrength.STRONG), BeliefMath.hedgeOf("Bəlkə sabah gedərəm"))
        assertEquals(Hedge("belke", HedgeStrength.STRONG), BeliefMath.hedgeOf("belke sabah gederem"))
        assertEquals(Hedge("ola bilər", HedgeStrength.STRONG), BeliefMath.hedgeOf("Bu ola bilər"))
        assertEquals(Hedge("Əmin deyiləm", HedgeStrength.STRONG), BeliefMath.hedgeOf("Əmin deyiləm, amma martdadır"))
        assertEquals(Hedge("Deyəsən", HedgeStrength.WEAK), BeliefMath.hedgeOf("Deyəsən o gəlmir"))
        assertEquals(Hedge("Yəqin", HedgeStrength.WEAK), BeliefMath.hedgeOf("Yəqin ki gələcək"))
        assertEquals(Hedge("Məncə", HedgeStrength.WEAK), BeliefMath.hedgeOf("Məncə bu doğrudur"))
        assertEquals(Hedge("ehtimal", HedgeStrength.WEAK), BeliefMath.hedgeOf("Bu ehtimal ki doğrudur"))
    }

    @Test
    fun `plain statements and look-alike words carry no hedge`() {
        assertNull(BeliefMath.hedgeOf(""))
        assertNull(BeliefMath.hedgeOf("User lives in Baku"))
        assertNull(BeliefMath.hedgeOf("That is impossible"))
        assertNull(BeliefMath.hedgeOf("It is unlikely"))
        assertNull(BeliefMath.hedgeOf("Это невозможно"))
        assertNull(BeliefMath.hedgeOf("Yəqinliklə bilirəm"))
    }

    @Test
    fun `the strongest hedge wins`() {
        assertEquals(Hedge("maybe", HedgeStrength.STRONG), BeliefMath.hedgeOf("I think maybe Tuesday"))
    }

    @Test
    fun `worked examples from the plan`() {
        val ownerConfirm = evidence(1, EvidenceWeights.OWNER_CONFIRM, channel = EvidenceChannel.OWNER)
        assertEquals(0.962, BeliefMath.confidence(0.85, listOf(ownerConfirm), ownerConfirms = 1), 0.001)
        val contradiction = evidence(-1, EvidenceWeights.CONTRADICTION, channel = EvidenceChannel.CONTRADICTION)
        assertEquals(0.631, BeliefMath.confidence(0.85, listOf(contradiction), ownerConfirms = 0), 0.001)
        assertEquals(0.85, BeliefMath.confidence(0.85, emptyList(), ownerConfirms = 0), EPS)
        // A neutral note moves nothing.
        assertEquals(0.85, BeliefMath.confidence(0.85, listOf(evidence(0, 0.0)), ownerConfirms = 0), EPS)
    }

    @Test
    fun `confidence is capped at 0_97, and at 0_99 only after two owner confirmations`() {
        val owner1 = evidence(1, 1.5, EvidenceChannel.OWNER, key = "owner:1")
        val owner2 = evidence(1, 1.5, EvidenceChannel.OWNER, key = "owner:2")
        val said = evidence(1, 0.7, key = "said:c2")
        assertEquals(0.97, BeliefMath.confidence(0.85, listOf(owner1, said, said.copy(independenceKey = "said:c3")), ownerConfirms = 1), EPS)
        assertEquals(0.99, BeliefMath.confidence(0.85, listOf(owner1, owner2), ownerConfirms = 2), EPS)
        val against = (1..3).map { evidence(-1, 1.2, key = "against:$it") }
        assertEquals(0.03, BeliefMath.confidence(0.40, against, ownerConfirms = 0), EPS)
    }

    @Test
    fun `the starting confidence is clamped before log-odds, so certainty never sticks`() {
        // Unclamped, logit(1.0) is infinite and no evidence could ever lower it.
        val contradiction = evidence(-1, 1.2)
        assertEquals(0.9675, BeliefMath.confidence(1.0, listOf(contradiction), ownerConfirms = 0), 0.001)
        val support = listOf(evidence(1, 1.5, key = "a"), evidence(1, 1.5, key = "b"), evidence(1, 0.7, key = "c"))
        assertEquals(0.290, BeliefMath.confidence(0.0, support, ownerConfirms = 0), 0.001)
        assertEquals(0.97, BeliefMath.confidence(1.0, emptyList(), ownerConfirms = 0), EPS)
    }

    private companion object {
        const val EPS = 1e-9
    }
}

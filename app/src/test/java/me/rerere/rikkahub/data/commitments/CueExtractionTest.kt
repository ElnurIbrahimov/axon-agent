package me.rerere.rikkahub.data.commitments

import java.time.ZoneId
import java.time.ZonedDateTime
import me.rerere.rikkahub.data.ai.buildCombinedExtractionPrompt
import me.rerere.rikkahub.data.ai.parseCombinedExtraction
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory plan 3.3 - implicit cues ride on the same extraction reply: a commitment may carry
 * `"cue":{"type":"...","value":"..."}` only when he tied it to a situation. Unknown types and
 * over-long values are dropped (the commitment itself stays); nothing is ever inferred in code.
 */
class CueExtractionTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val now: Long = ZonedDateTime.of(2026, 11, 23, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun parse(items: String) = parseCommitments("""{"commitments":[$items]}""", now, zone)

    @Test
    fun `both prompts ask for a cue only when he tied the task to a situation`() {
        for (prompt in listOf(buildCommitmentExtractionPrompt("user: hi"), buildCombinedExtractionPrompt("user: hi"))) {
            assertTrue(prompt.contains("\"cue\":{\"type\":\"...\",\"value\":\"...\"}"))
            assertTrue(prompt.contains("when Ilqar writes"))
            assertTrue(prompt.contains("Never invent a cue"))
        }
    }

    @Test
    fun `a stated cue of each type is parsed`() {
        val drafts = parseCommitments(
            """{"commitments":[
                {"text":"Ask Ilqar about the dataset","due":null,"cue":{"type":"person","value":"Ilqar"}},
                {"text":"Archive the old newsletters","due":null,"cue":{"type":"app","value":"Gmail"}},
                {"text":"Return the borrowed charger","due":null,"cue":{"type":"PLACE","value":" office "}}
            ]}""",
            now, zone,
        )
        assertEquals(
            listOf(CueDraft("person", "Ilqar"), CueDraft("app", "Gmail"), CueDraft("place", "office")),
            drafts.map { it.cue },
        )
        val more = parse(
            """{"text":"Back up the phone photos","cue":{"type":"wifi_charging","value":""}},""" +
                """{"text":"Bring up the hiring plan","cue":{"type":"calendar","value":"standup"}},""" +
                """{"text":"Share the Q4 budget numbers","cue":{"type":"topic","value":"budget"}}""",
        )
        assertEquals(
            listOf(CueDraft(CueTypes.WIFI_CHARGING, ""), CueDraft(CueTypes.CALENDAR, "standup"), CueDraft(CueTypes.TOPIC, "budget")),
            more.map { it.cue },
        )
    }

    @Test
    fun `an unknown type drops the cue but keeps the commitment`() {
        val drafts = parse("""{"text":"Water the balcony plants","cue":{"type":"weather","value":"rain"}}""")
        assertEquals(listOf("Water the balcony plants"), drafts.map { it.text })
        assertNull(drafts.single().cue)
    }

    @Test
    fun `no cue when none was stated`() {
        // Fixture: what the extractor returns for "I'll ask Ilqar about the dataset when he writes, and send
        // Sarah the draft on Friday" when it follows the rules for the second promise only. The words
        // "when he writes" inside the text never become a cue in code.
        val raw = """{"commitments":[
            {"text":"Send Sarah the draft","due":"2026-11-27T18:00"},
            {"text":"Ask Ilqar about the dataset when he writes","due":null,"cue":null},
            {"text":"Call the bank about the card","due":null,"cue":"person"}
        ]}"""
        val drafts = parseCommitments(raw, now, zone)
        assertEquals(3, drafts.size)
        assertTrue(drafts.all { it.cue == null })
    }

    @Test
    fun `a value over 60 chars or a missing value drops the cue`() {
        val sixty = "x".repeat(CUE_VALUE_MAX_CHARS)
        val kept = parse("""{"text":"Ask about the long name","cue":{"type":"person","value":"$sixty"}}""")
        assertEquals(sixty, kept.single().cue?.value)
        val long = parse("""{"text":"Ask about the long name","cue":{"type":"person","value":"${sixty}y"}}""")
        assertNull(long.single().cue)
        val missing = parse("""{"text":"Ask about the missing name","cue":{"type":"person"}}""")
        assertNull(missing.single().cue)
        val nullWord = parse("""{"text":"Ask about the missing name","cue":{"type":"app","value":"null"}}""")
        assertNull(nullWord.single().cue)
    }

    @Test
    fun `the combined reply carries the cue`() {
        val raw = """{"memories":{"ops":[]},"commitments":[{"text":"Ask Ilqar about the dataset","due":null,"cue":{"type":"person","value":"İlqar"}}]}"""
        val (_, drafts) = parseCombinedExtraction(raw, now, zone)
        assertEquals(CueDraft(CueTypes.PERSON, "İlqar"), drafts.single().cue)
    }

    @Test
    fun `topic keywords are folded, split and stripped of filler`() {
        assertEquals(listOf("budget", "plan"), topicKeywords("the Budget, plan"))
        assertEquals(listOf("baki", "sebnem"), topicKeywords("Bakı Şəbnəm"))
        assertEquals(emptyList<String>(), topicKeywords("about the, и"))
    }

    @Test
    fun `a name matches exactly first, a single partial match next, never a guess`() {
        val apps = listOf(
            LaunchableApp("Gmail", "com.google.android.gm"),
            LaunchableApp("Google Maps", "com.google.android.apps.maps"),
            LaunchableApp("Google Drive", "com.google.android.apps.docs"),
        )
        assertEquals("com.google.android.gm", bestNameMatch("gmail", apps) { it.label }?.pkg)
        assertEquals("com.google.android.apps.maps", bestNameMatch("maps", apps) { it.label }?.pkg)
        // "Google" is in two app names: not taken.
        assertNull(bestNameMatch("google", apps) { it.label })
        assertNull(bestNameMatch("", apps) { it.label })
    }

    @Test
    fun `cue specs keep his words when nothing matches`() {
        val office = KnownPlaceEntity(placeKey = "40.409,49.867", label = "Ofis", namedByOwner = true, lat = 40.409, lng = 49.867)
        assertEquals(
            CueSpec(type = CueTypes.PLACE, placeKey = "40.409,49.867", placeLabel = "Ofis"),
            cueSpecOf(CueDraft(CueTypes.PLACE, "ofis"), emptyList(), listOf(office)),
        )
        assertEquals(
            CueSpec(type = CueTypes.APP, pkg = null, appLabel = "Notion"),
            cueSpecOf(CueDraft(CueTypes.APP, "Notion"), emptyList(), emptyList()),
        )
        assertNull(cueSpecOf(CueDraft(CueTypes.TOPIC, "the"), emptyList(), emptyList()))
        assertNull(cueSpecOf(CueDraft("weather", "rain"), emptyList(), emptyList()))
    }
}

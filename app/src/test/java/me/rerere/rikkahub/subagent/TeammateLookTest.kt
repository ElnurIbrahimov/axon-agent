package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeammateLookTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `an old profile without look or image decodes unchanged`() {
        val old = """{"name":"Atlas","avatar":"🔎","accent":"slate"}"""
        val p = json.decodeFromString(SubAgentProfile.serializer(), old)
        assertNull(p.look)
        assertNull(p.image)
        assertEquals("🔎", p.avatar)
    }

    @Test
    fun `a look round-trips`() {
        val p = SubAgentProfile(name = "Atlas", look = TeammateLook("ring", "gold", 3), image = null)
        val back = json.decodeFromString(SubAgentProfile.serializer(), json.encodeToString(SubAgentProfile.serializer(), p))
        assertEquals(TeammateLook("ring", "gold", 3), back.look)
    }

    @Test
    fun `unknown wire values fall back`() {
        assertEquals(SculptForm.STONE, SculptForm.fromWire("cube"))
        assertEquals(SculptFinish.SATIN, SculptFinish.fromWire(null))
    }

    private fun sculpture(look: TeammateLook) =
        TeammateFaceSource.Sculpture(SculptForm.fromWire(look.form), SculptFinish.fromWire(look.finish), look.variant)

    @Test
    fun `face resolution order is image, look, an old template's emoji, default - never an emoji face`() {
        val look = TeammateLook("spark", "satin", 0)
        assertEquals("file:///a.png", (teammateFaceSource("A", look, "file:///a.png", "🔎") as TeammateFaceSource.Image).uri)
        assertEquals(TeammateFaceSource.Sculpture(SculptForm.SPARK, SculptFinish.SATIN, 0), teammateFaceSource("A", look, null, "🔎"))
        assertEquals(TeammateFaceSource.Sculpture(SculptForm.STONE, SculptFinish.GOLD, 0), teammateFaceSource("A", null, " ", "🔎"))
        // An emoji he picked under the old picker: the sculpture its name grows.
        assertEquals(sculpture(defaultLook("A")), teammateFaceSource("A", null, null, "🐱"))
        assertTrue(teammateFaceSource("Atlas", null, null, null) is TeammateFaceSource.Sculpture)
    }

    @Test
    fun `a teammate made from an old template wears that template's sculpture`() {
        // The pairs the templates had before sculptures (git show 13613b81:.../SubAgentTemplates.kt).
        val old = mapOf(
            "🔎" to TeammateLook("stone", "gold"),
            "✍️" to TeammateLook("spark", "satin"),
            "🧐" to TeammateLook("ring", "satin"),
            "💻" to TeammateLook("pebble", "speckled"),
            "🤨" to TeammateLook("ring", "speckled"),
        )
        for ((emoji, look) in old) {
            assertEquals(emoji, sculpture(look), teammateFaceSource("Anyone", null, null, emoji))
            assertEquals(emoji, sculpture(look), (teammateFaceSource("Anyone", null, "file:///a.png", " $emoji ") as TeammateFaceSource.Image).fallback)
        }
    }

    @Test
    fun `a picture carries the sculpture shown if it will not load - its look, else its name's`() {
        assertEquals(
            TeammateFaceSource.Image("file:///a.png", TeammateFaceSource.Sculpture(SculptForm.RING, SculptFinish.GOLD, 2)),
            teammateFaceSource("A", TeammateLook("ring", "gold", 2), "file:///a.png", null),
        )
        val grown = defaultLook("Atlas")
        assertEquals(
            TeammateFaceSource.Image(
                "file:///a.png",
                TeammateFaceSource.Sculpture(SculptForm.fromWire(grown.form), SculptFinish.fromWire(grown.finish), grown.variant),
            ),
            teammateFaceSource("Atlas", null, "file:///a.png", null),
        )
    }

    @Test
    fun `the default look is stable per name and stones get gold seams`() {
        assertEquals(defaultLook("Atlas"), defaultLook(" atlas "))
        val stone = (0 until 200).map { defaultLook("n$it") }.first { it.form == SculptForm.STONE.wire }
        assertEquals(SculptFinish.GOLD.wire, stone.finish)
        assertEquals(4, (0 until 200).map { defaultLook("n$it").form }.toSet().size)
    }

    @Test
    fun `params are stable per name and variant and stay in range`() {
        assertArrayEquals(sculptParams("Atlas", 0), sculptParams("atlas", 0), 0f)
        assertFalse(sculptParams("Atlas", 0).contentEquals(sculptParams("Atlas", 1)))
        assertFalse(sculptParams("Atlas", 0).contentEquals(sculptParams("Quill", 0)))
        repeat(50) { v ->
            val p = sculptParams("x$v", v)
            assertTrue(p[0] in 5f..9f && p[0] == kotlin.math.floor(p[0]))
            assertTrue(p[1] in 0f..6.2832f && p[2] in 0f..10f && p[3] in 0f..1f)
        }
    }

    @Test
    fun `templates bring a look instead of an emoji`() {
        val p = SubAgentTemplates.profile(SubAgentTemplates.all.first(), emptyList(), null)
        assertTrue(p.look != null)
        assertNull(p.avatar)
    }
}

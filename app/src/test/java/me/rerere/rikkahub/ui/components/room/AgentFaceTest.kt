package me.rerere.rikkahub.ui.components.room

import kotlinx.serialization.json.Json
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.subagent.SculptFinish
import me.rerere.rikkahub.subagent.SculptForm
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.subagent.TeammateLook
import me.rerere.rikkahub.subagent.defaultLook
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** One face for room members and teammates: where it comes from, and when it turns at rest. */
class AgentFaceTest {

    private fun sculpture(look: TeammateLook) =
        TeammateFaceSource.Sculpture(SculptForm.fromWire(look.form), SculptFinish.fromWire(look.finish), look.variant)

    // ---- where an assistant's face comes from ----

    @Test
    fun `an assistant with a picture keeps it, with the sculpture its name grows behind it`() {
        val face = assistantFaceSource("Rex", Avatar.Image("file:///rex.png"), look = null)
        assertEquals(TeammateFaceSource.Image("file:///rex.png", sculpture(defaultLook("Rex"))), face)
    }

    @Test
    fun `an emoji avatar becomes the sculpture its name grows, never an emoji face`() {
        // Even an emoji an old teammate template used: an assistant is not a template.
        assertEquals(sculpture(defaultLook("Rex")), assistantFaceSource("Rex", Avatar.Emoji("🔎"), look = null))
        assertEquals(sculpture(defaultLook("Juno")), assistantFaceSource("Juno", Avatar.Emoji("🐱"), look = null))
    }

    @Test
    fun `no avatar, or a blank picture, is the sculpture`() {
        assertEquals(sculpture(defaultLook("Vera")), assistantFaceSource("Vera", Avatar.Dummy, look = null))
        assertEquals(sculpture(defaultLook("Vera")), assistantFaceSource("Vera", Avatar.Image("  "), look = null))
    }

    @Test
    fun `a look he picked wins over the name's, behind a picture too`() {
        val look = TeammateLook("ring", "gold", 2)
        val picked = TeammateFaceSource.Sculpture(SculptForm.RING, SculptFinish.GOLD, 2)
        assertEquals(picked, assistantFaceSource("Rex", Avatar.Dummy, look))
        assertEquals(picked, assistantFaceSource("Rex", Avatar.Emoji("🔎"), look))
        assertEquals(TeammateFaceSource.Image("file:///rex.png", picked), assistantFaceSource("Rex", Avatar.Image("file:///rex.png"), look))
    }

    @Test
    fun `an assistant saved before looks decodes with none`() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString(Assistant.serializer(), """{"name":"Rex","accent":"slate"}""")
        assertNull(old.look)
        val back = json.decodeFromString(Assistant.serializer(), json.encodeToString(Assistant.serializer(), old.copy(look = TeammateLook("spark", "satin", 1))))
        assertEquals(TeammateLook("spark", "satin", 1), back.look)
    }

    @Test
    fun `each room member carries its face, glazed in its room colour`() {
        val rex = Assistant(name = "Rex", accent = "plum", look = TeammateLook("pebble", "speckled", 0))
        val vera = Assistant(name = "Vera", avatar = Avatar.Image("file:///vera.png"))
        val roster = RoomRoster.of(rex.id, listOf(rex.id, vera.id), listOf(rex, vera), dark = false, defaultName = "Default assistant")
        assertEquals(TeammateFaceSource.Sculpture(SculptForm.PEBBLE, SculptFinish.SPECKLED, 0), roster.peer(rex.id)!!.face)
        assertEquals(Kiln.PLUM, roster.peer(rex.id)!!.ink.kiln)
        assertEquals(TeammateFaceSource.Image("file:///vera.png", sculpture(defaultLook("Vera"))), roster.peer(vera.id)!!.face)
    }

    @Test
    fun `a member with no name is called the default name in the room, and keeps its own face`() {
        val rex = Assistant(name = "Rex")
        val nameless = Assistant(name = "")
        val roster = RoomRoster.of(rex.id, listOf(rex.id, nameless.id), listOf(rex, nameless), dark = false, defaultName = "Default assistant")
        assertEquals(listOf("Rex", "Default assistant"), roster.members.map { it.name })
        // The top bar, its line and the drawer row read the roster's names: no "Rex, " with nothing after.
        assertEquals("Rex, Default assistant", roomTitle("", "", roster.members.map { it.name }, ", "))
        assertEquals(assistantFaceSource("", nameless.avatar, nameless.look), roster.peer(nameless.id)!!.face)
    }

    @Test
    fun `an agent seen on its own wears its own colour`() {
        val id = Uuid.parse("aaaaaaaa-0000-0000-0000-000000000001")
        assertEquals(Kiln.TEAL, ownKiln(id, "teal"))
        assertEquals(AgentColors.autoKiln(id), ownKiln(id, null))
        assertEquals(AgentColors.autoKiln(id), ownKiln(id, "no-such-colour"))
    }

    // ---- when a face turns at rest ----

    @Test
    fun `a face at rest turns slowly only while it is on screen`() {
        for (rest in listOf(RingPresence.IDLE, RingPresence.QUEUED, RingPresence.RAISED_HAND, RingPresence.DONE)) {
            assertTrue("$rest on screen", faceTurnsAtRest(visible = true, reduced = false, presence = rest))
            assertFalse("$rest off screen", faceTurnsAtRest(visible = false, reduced = false, presence = rest))
        }
    }

    @Test
    fun `reduced motion keeps every face still`() {
        for (presence in RingPresence.entries) {
            assertFalse("$presence", faceTurnsAtRest(visible = true, reduced = true, presence = presence))
        }
    }

    @Test
    fun `a face that needs him, passed or failed holds still even on screen`() {
        for (held in listOf(RingPresence.NEEDS_YOU, RingPresence.PASSED, RingPresence.FAILED)) {
            assertFalse("$held", faceTurnsAtRest(visible = true, reduced = false, presence = held))
        }
    }

    @Test
    fun `a working face is not at rest - its own turn is the working one`() {
        assertFalse(faceTurnsAtRest(visible = true, reduced = false, presence = RingPresence.THINKING))
        assertFalse(faceTurnsAtRest(visible = true, reduced = false, presence = RingPresence.WORKING))
    }

    @Test
    fun `the ring thins with the face, teammates keep theirs`() {
        // (ring, gap): the side panel's 30dp and the sheets' 56dp and 132dp teammate faces as before.
        assertEquals(2.dp to 1.dp, faceRing(132.dp))
        assertEquals(2.dp to 1.dp, faceRing(56.dp))
        assertEquals(1.5.dp to 1.dp, faceRing(30.dp))
        assertEquals(1.dp to 0.5.dp, faceRing(22.dp))
    }
}

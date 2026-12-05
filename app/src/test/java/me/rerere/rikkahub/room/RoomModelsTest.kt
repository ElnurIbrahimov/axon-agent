package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The "+" sheet's Model and Thinking in a room (they apply to everyone) and the room's send gate. */
class RoomModelsTest {

    private val flash = Model(modelId = "deepseek-flash", displayName = "DeepSeek Flash")
    private val thinker = Model(modelId = "deepseek-pro", displayName = "DeepSeek Pro", abilities = listOf(ModelAbility.REASONING))
    private val axon = Assistant(name = "Axon")
    private val rex = Assistant(name = "Rex")
    private val vera = Assistant(name = "Vera")
    private val members = listOf(axon.id, rex.id, vera.id)

    /** No member has a model of its own, and the app's default is a model that does not exist. */
    private fun settings(assistants: List<Assistant> = listOf(axon, rex, vera), default: Uuid = Uuid.random()) =
        Settings.dummy().copy(
            assistants = assistants,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(flash, thinker))),
            chatModelId = default,
        )

    private fun room(config: RoomConfig = RoomConfig(), participants: List<Uuid> = listOf(rex.id, vera.id), mode: RoomMode = RoomMode.MENTION) =
        Conversation(
            assistantId = axon.id,
            messageNodes = emptyList(),
            participants = participants,
            roomHostId = axon.id,
            roomMode = mode,
            roomConfig = config,
        )

    // ---- the send gate ----

    @Test
    fun `a room sends when at least one member has a model, and asks when none does`() {
        val none = RoomConfig()
        assertFalse(RoomModels.canSend(none, members, settings()))

        val some = RoomConfig(models = mapOf(rex.id.toString() to flash.id.toString()))
        assertTrue(RoomModels.canSend(some, members, settings()))

        val all = RoomModels.forEveryone(RoomConfig(), members, flash.id)
        assertTrue(RoomModels.canSend(all, members, settings()))

        // A member's own model counts too, and so does the app's default.
        assertTrue(RoomModels.canSend(none, members, settings(listOf(axon, rex.copy(chatModelId = thinker.id), vera))))
        assertTrue(RoomModels.canSend(none, members, settings(default = flash.id)))
    }

    @Test
    fun `a model id that is not in the providers does not count`() {
        val gone = Uuid.random()
        val config = RoomModels.forEveryone(RoomConfig(), members, gone)
        assertFalse(RoomModels.canSend(config, members, settings()))
        // Its room model wins over a member's own one, so that member has nothing to send with.
        assertFalse(RoomModels.canSend(config, members, settings(listOf(axon, rex.copy(chatModelId = flash.id), vera))))
        // A member that was deleted has no model.
        assertFalse(RoomModels.canSend(RoomConfig(), listOf(Uuid.random()), settings(default = flash.id)))
    }

    @Test
    fun `the gate is the room's only in a room of two or more`() {
        assertNull("a plain chat keeps its own gate", RoomModels.sendGate(room(mode = RoomMode.NONE), settings()))
        assertNull("a room of one is a 1:1 chat", RoomModels.sendGate(room(participants = emptyList()), settings()))
        assertEquals(false, RoomModels.sendGate(room(), settings()))
        val picked = RoomModels.forEveryone(RoomConfig(), members, flash.id)
        assertEquals(true, RoomModels.sendGate(room(picked), settings()))
    }

    // ---- apply to everyone ----

    @Test
    fun `a model picked for the room becomes every member's room model`() {
        val earlier = RoomConfig(models = mapOf(rex.id.toString() to thinker.id.toString(), "left-the-room" to thinker.id.toString()))
        val picked = RoomModels.forEveryone(earlier, members, flash.id)

        members.forEach { assertEquals(flash.id, picked.modelOf(it)) }
        assertEquals("an entry for someone else stays", thinker.id.toString(), picked.models["left-the-room"])
        // Per-member models still work afterwards.
        val changed = picked.copy(models = picked.models + (vera.id.toString() to thinker.id.toString()))
        assertEquals(thinker.id, changed.modelOf(vera.id))
        assertEquals(flash.id, changed.modelOf(rex.id))
    }

    @Test
    fun `a member added later gets the model the room shares, and nothing when it is mixed`() {
        val newcomer = Uuid.random()
        val shared = RoomModels.forEveryone(RoomConfig(), members, flash.id)
        assertEquals(flash.id, RoomModels.joining(shared, members, newcomer).modelOf(newcomer))

        val mixed = shared.copy(models = shared.models + (vera.id.toString() to thinker.id.toString()))
        assertNull(RoomModels.joining(mixed, members, newcomer).modelOf(newcomer))

        val oneHasNone = RoomConfig(models = mapOf(rex.id.toString() to flash.id.toString(), vera.id.toString() to flash.id.toString()))
        assertNull("the host has no room model", RoomModels.joining(oneHasNone, members, newcomer).modelOf(newcomer))
    }

    // ---- what the rows show ----

    @Test
    fun `the Model row names the one model, else says Mixed, else asks for one`() {
        val viaDefault = RoomModels.pick(RoomConfig(), members, settings(default = flash.id))
        assertEquals(RoomModels.Pick.One(flash), viaDefault)

        val picked = RoomModels.forEveryone(RoomConfig(), members, thinker.id)
        assertEquals(RoomModels.Pick.One(thinker), RoomModels.pick(picked, members, settings()))

        val mixed = picked.copy(models = picked.models + (vera.id.toString() to flash.id.toString()))
        assertEquals(RoomModels.Pick.Mixed, RoomModels.pick(mixed, members, settings()))

        assertEquals(RoomModels.Pick.None, RoomModels.pick(RoomConfig(), members, settings()))
        val missing = RoomModels.forEveryone(RoomConfig(), members, Uuid.random())
        assertEquals(RoomModels.Pick.None, RoomModels.pick(missing, members, settings()))
    }

    @Test
    fun `the Thinking row shows when any member can think, with the room's level or each agent's own`() {
        val oneThinks = RoomConfig(models = mapOf(vera.id.toString() to thinker.id.toString()))
        val summary = RoomModels.summary(oneThinks, members, settings(default = flash.id))
        assertTrue(summary.canReason)
        assertNull("each agent's own", summary.reasoning)
        assertEquals(RoomModels.Pick.Mixed, summary.model)

        assertFalse(RoomModels.summary(RoomConfig(), members, settings(default = flash.id)).canReason)
        val set = RoomModels.summary(oneThinks.copy(reasoning = ReasoningLevel.HIGH.name), members, settings(default = flash.id))
        assertEquals(ReasoningLevel.HIGH, set.reasoning)
    }

    // ---- the turn ----

    @Test
    fun `a room member's turn thinks at the room's level, else at its own`() {
        val high = RoomConfig(reasoning = ReasoningLevel.HIGH.name)
        assertEquals(ReasoningLevel.HIGH, RoomModels.reasoningFor(room(high), rex.id, ReasoningLevel.LOW))
        assertEquals("each agent's own", ReasoningLevel.LOW, RoomModels.reasoningFor(room(), rex.id, ReasoningLevel.LOW))
        assertEquals("a plain chat", ReasoningLevel.LOW, RoomModels.reasoningFor(room(high, mode = RoomMode.NONE), axon.id, ReasoningLevel.LOW))
        assertEquals("not a member's turn", ReasoningLevel.LOW, RoomModels.reasoningFor(room(high), null, ReasoningLevel.LOW))
        assertEquals("a room of one", ReasoningLevel.LOW, RoomModels.reasoningFor(room(high, participants = emptyList()), axon.id, ReasoningLevel.LOW))
    }

    // ---- stored rooms ----

    @Test
    fun `a room saved before the Thinking pick reads each agent's own`() {
        val old = RoomConfig.decode("""{"models":{"${rex.id}":"${flash.id}"},"purpose":"Trip","leadFirst":false}""")
        assertNull(old.reasoning)
        assertNull(old.reasoningLevel)
        assertEquals("Trip", old.purpose)
        assertEquals(flash.id, old.modelOf(rex.id))
        assertFalse(old.leadFirst)

        assertFalse("nothing is written while unset", RoomConfig.encode(RoomConfig()).contains("reasoning"))
        val saved = RoomConfig.decode(RoomConfig.encode(RoomConfig(reasoning = ReasoningLevel.XHIGH.name)))
        assertEquals(ReasoningLevel.XHIGH, saved.reasoningLevel)
        assertNull("an unknown level reads as each agent's own", RoomConfig(reasoning = "ultra").reasoningLevel)
    }
}

package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.room.RoomRoster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Task 9: every member has a voice and a role from the first minute. One short call drafts what a
 * member lacks; it only ever fills blank fields, re-checked when the answer arrives.
 */
class RoomPersonaDraftTest {

    // ---- one call, both fields ----

    @Test
    fun `a member with no role is asked for its voice card and its role in one answer`() {
        val prompt = RoomVoiceCard.prompt(name = "Rex", systemPrompt = "You are Rex. You track money and you are blunt.")
        assertTrue(prompt, prompt.contains("Also write its role in the room"))
        assertTrue(prompt, prompt.contains("at most ${RoomVoiceCard.ROLE_MAX_CHARS} characters"))
        assertTrue(prompt, prompt.endsWith("Answer with two lines:\nVoice: <the card>\nRole: <the role>"))
        assertTrue(prompt, prompt.contains("You track money and you are blunt."))
        // A member that has a role is asked for the card only, as the Draft button always did.
        val withRole = RoomVoiceCard.prompt(name = "Rex", systemPrompt = "You are Rex.", role = "budget")
        assertFalse(withRole, withRole.contains("Also write its role"))
        assertTrue(withRole, withRole.endsWith("Answer with the line only."))
    }

    @Test
    fun `the answer is read as a card and a role, in either order, labelled or not`() {
        assertEquals(
            RoomPersona(voice = "blunt numbers guy, sceptical, short", role = "money and budgets"),
            RoomVoiceCard.parseDraft("Voice: blunt numbers guy, sceptical, short\nRole: money and budgets"),
        )
        assertEquals(
            RoomPersona(voice = "warm planner, concrete", role = "travel and bookings"),
            RoomVoiceCard.parseDraft("**Role:** Travel and bookings.\n**Voice card:** warm planner, concrete")
                .let { it.copy(role = it.role?.lowercase()) },
        )
        assertEquals(
            "an unlabelled first line is the card",
            RoomPersona(voice = "dry, exact", role = null),
            RoomVoiceCard.parseDraft("```\n- dry, exact\n```"),
        )
        assertEquals(RoomPersona(voice = "warm planner, concrete", role = "food"), RoomVoiceCard.parseDraft("Juno: warm planner, concrete\nRole: food", name = "Juno"))
    }

    @Test
    fun `labels in bold or underlined are labels, not part of the card`() {
        assertEquals(
            RoomPersona(voice = "blunt numbers guy, short", role = "travel and bookings"),
            RoomVoiceCard.parseDraft("**Voice**: blunt numbers guy, short\n**Role**: travel and bookings"),
        )
        assertEquals(
            "a bold role first is still the role",
            RoomPersona(voice = "dry, exact", role = "travel"),
            RoomVoiceCard.parseDraft("**Role**: travel\n**Voice**: dry, exact"),
        )
        assertEquals(
            RoomPersona(voice = "dry, exact", role = "money and budgets"),
            RoomVoiceCard.parseDraft("__Role__: money and budgets\n* Voice: dry, exact"),
        )
        assertEquals("blunt numbers guy", RoomVoiceCard.parse("**Voice**: blunt numbers guy"))
        assertEquals("blunt numbers guy", RoomVoiceCard.parse("__Voice card:__ blunt numbers guy"))
        assertEquals("a colon inside a card is kept", "warm planner: concrete", RoomVoiceCard.parse("warm planner: concrete"))
    }

    @Test
    fun `the card and the role are asked in the language of the agent's instructions`() {
        val prompt = RoomVoiceCard.prompt(name = "Rex", systemPrompt = "Ты Рекс.")
        assertTrue(prompt, prompt.contains("in the language of the agent's instructions (English if there are none)"))
        assertTrue("the labels stay as they are, so they can be read", prompt.contains("keep the labels Voice: and Role: as they are"))
        val withRole = RoomVoiceCard.prompt(name = "Rex", systemPrompt = "Ты Рекс.", role = "бюджет")
        assertTrue(withRole, withRole.contains("in the language of the agent's instructions (English if there are none)"))
    }

    @Test
    fun `the Draft button's call also fills a blank role, and never his`() = runBlocking {
        var stored = Assistant(name = "Rex")
        val card = draftVoiceFillingRole(stored, ask = { "Voice: blunt numbers guy\nRole: money and budgets" }) { fill -> stored = fill(stored) }
        assertEquals("the card goes back to the editor", "blunt numbers guy", card)
        assertEquals("money and budgets", stored.roomRole)
        assertEquals("the card itself is the editor's to save", "", stored.roomVoice)
        var his = Assistant(name = "Rex")
        draftVoiceFillingRole(his, ask = {
            his = his.copy(roomRole = "my role")
            "Voice: dry, exact\nRole: money"
        }) { fill -> his = fill(his) }
        assertEquals("my role", his.roomRole)
    }

    @Test
    fun `an unusable answer gives nothing, and a long role is cut at a word`() {
        assertEquals(RoomPersona(), RoomVoiceCard.parseDraft(""))
        assertEquals(RoomPersona(), RoomVoiceCard.parseDraft("Sorry, I need the agent's instructions.\nRole: I can't tell"))
        val role = RoomVoiceCard.parseDraft("Voice: dry, exact\nRole: research, sources, fact checks, long reads, citations and careful summaries")
            .role!!
        assertTrue(role, role.length <= RoomVoiceCard.ROLE_MAX_CHARS)
        assertFalse(role, role.endsWith(","))
        assertTrue(role, role.startsWith("research, sources"))
    }

    // ---- draft only what is blank, re-checked at write ----

    @Test
    fun `a draft fills only blank fields and never his own text`() {
        val drafted = RoomPersona(voice = "blunt numbers guy", role = "money")
        val filled = drafted.fill(Assistant(name = "Rex"))
        assertEquals("blunt numbers guy", filled.roomVoice)
        assertEquals("money", filled.roomRole)
        val his = Assistant(name = "Rex", roomVoice = "my card", roomRole = "my role")
        assertEquals(his, drafted.fill(his))
        assertEquals("my role", drafted.fill(Assistant(name = "Rex", roomRole = "my role")).roomRole)
        assertEquals("blunt numbers guy", drafted.fill(Assistant(name = "Rex", roomRole = "my role")).roomVoice)
        assertEquals("a missing half stays blank", "", RoomPersona(voice = "dry").fill(Assistant(name = "Rex")).roomRole)
        assertTrue(RoomPersona.missing(Assistant(name = "Rex", roomVoice = "dry")))
        assertTrue(RoomPersona.missing(Assistant(name = "Rex", roomRole = "money")))
        assertFalse(RoomPersona.missing(Assistant(name = "Rex", roomVoice = "dry", roomRole = "money")))
    }

    @Test
    fun `an edit he makes while the call runs wins, and the rest is filled`() = runBlocking {
        val rex = Assistant(name = "Rex", systemPrompt = "You are Rex, a blunt numbers guy.")
        var stored = rex
        val asked = mutableListOf<String>()
        fillMissingPersona(
            rex,
            ask = { prompt ->
                asked += prompt
                stored = stored.copy(roomRole = "my own role") // he typed it while the call ran
                "Voice: blunt numbers guy, short\nRole: money and budgets"
            },
            write = { fill -> stored = fill(stored) },
        )
        assertEquals("one call", 1, asked.size)
        assertEquals("my own role", stored.roomRole)
        assertEquals("blunt numbers guy, short", stored.roomVoice)
    }

    @Test
    fun `nothing missing means no call, and a failed call writes nothing`() = runBlocking {
        var calls = 0
        var writes = 0
        val full = Assistant(name = "Rex", roomVoice = "dry", roomRole = "money")
        fillMissingPersona(full, ask = { calls++; "Voice: x y z" }, write = { writes++ })
        assertEquals(0, calls)
        val blank = Assistant(name = "Rex")
        // A timeout or a failure reaches here as no answer (a thrown failure is logged as null first).
        fillMissingPersona(blank, ask = { null }, write = { writes++ })
        fillMissingPersona(blank, ask = { "Sorry, I cannot help with that." }, write = { writes++ })
        fillMissingPersona(blank, ask = { "ok" }, write = { writes++ })
        assertEquals("a failed draft stays blank, silently", 0, writes)
    }

    // ---- the draft's model ----

    private val fast = Model(modelId = "fast-model", displayName = "Fast")
    private val own = Model(modelId = "own-model", displayName = "Own")
    private val global = Model(modelId = "global-model", displayName = "Global")
    private val on = ProviderSetting.OpenAI(name = "On", models = listOf(fast, own, global))

    @Test
    fun `the draft runs on the fast model when he set one, at its own reasoning level`() {
        val settings = Settings(providers = listOf(on), fastModelId = fast.id, fastModelReasoningLevel = ReasoningLevel.LOW)
        val model = roomDraftModel(settings, Assistant(chatModelId = own.id))!!
        assertEquals(fast.id, model.model.id)
        assertEquals(ReasoningLevel.LOW, model.reasoning)
        assertTrue(model.maxTokens in 60..400)
    }

    @Test
    fun `no fast model - the member's own model with no reasoning, room for a model that thinks`() {
        val settings = Settings(providers = listOf(on), fastModelId = Uuid.random(), chatModelId = global.id, fastModelReasoningLevel = ReasoningLevel.HIGH)
        val mine = roomDraftModel(settings, Assistant(chatModelId = own.id))!!
        assertEquals(own.id, mine.model.id)
        assertEquals(ReasoningLevel.OFF, mine.reasoning)
        assertEquals("no model of its own: the chat model", global.id, roomDraftModel(settings, Assistant())!!.model.id)
        val thinking = own.copy(abilities = listOf(ModelAbility.REASONING))
        val withThinking = settings.copy(providers = listOf(on.copy(models = listOf(fast, thinking, global))))
        val drafted = roomDraftModel(withThinking, Assistant(chatModelId = thinking.id))!!
        assertEquals(ReasoningLevel.OFF, drafted.reasoning)
        assertTrue("its thinking counts against the limit", drafted.maxTokens >= 2_000)
        assertTrue(drafted.timeoutMs > mine.timeoutMs)
        assertNull("nothing can run: no call", roomDraftModel(Settings(providers = listOf(on), fastModelId = Uuid.random(), chatModelId = Uuid.random()), Assistant()))
    }

    // ---- the role line ----

    @Test
    fun `the hero shows the role only, and nothing when it is blank`() {
        val rex = Assistant(name = "Rex", roomRole = " money and budgets ", roomVoice = "blunt numbers guy")
        val vera = Assistant(name = "Vera", roomVoice = "warm planner")
        val roster = RoomRoster.of(rex.id, listOf(rex.id, vera.id), listOf(rex, vera), dark = false, defaultName = "Default assistant")
        assertEquals("money and budgets", roster.peer(rex.id)!!.role)
        assertEquals("no role, no line (the voice card is not a role)", "", roster.peer(vera.id)!!.role)
    }
}

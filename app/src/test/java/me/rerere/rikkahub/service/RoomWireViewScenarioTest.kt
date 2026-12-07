package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * A room turn in the real engine: the member who answers reads the others as quoted lines from its
 * own seat, while the transcript keeps everyone's own words and tags the new reply with its member;
 * and "@" reaches each member under the name the room shows, the nameless one included, in the
 * language his phone is in now. Each member writes on its own model with a line ready, so a member
 * asked by mistake shows up in the transcript.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomWireViewScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
        // The nameless member's names are kept process-wide; the next test starts in English.
        RoomText.useDefaultMemberName(RoomText.DEFAULT_MEMBER_NAME_EN)
    }

    private val ownModel = Model(modelId = "rig-own", displayName = "Own model")
    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val junoModel = Model(modelId = "rig-juno", displayName = "Juno model")
    private val rex = Assistant(name = "Rex")
    private val juno = Assistant(name = "Juno")

    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + ownModel + rexModel + junoModel) },
            assistants = s.assistants + rex + juno,
        )
    }.also { rig = it }

    /** Anything the room does besides the members' turns (a title, a summary) runs on the chat model. */
    private fun spares(n: Int = 10) = Array(n) { reply("[]") }

    private fun said(who: Uuid, text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = who)

    /**
     * A chat room holding [history], hosted by [host] (null = the chat's own assistant), with
     * [others] (given the chat's own assistant) as the rest of the roster. Each member writes on its
     * own model in this room.
     */
    private fun room(rig: ChatEngineRig, history: List<UIMessage>, host: Uuid?, others: (Uuid) -> List<Uuid>): Uuid {
        val id = rig.newChat(history)
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = host ?: c.assistantId,
                    participants = others(c.assistantId),
                    roomConfig = c.roomConfig.copy(
                        models = mapOf(
                            c.assistantId.toString() to ownModel.id.toString(),
                            rex.id.toString() to rexModel.id.toString(),
                            juno.id.toString() to junoModel.id.toString(),
                        ),
                    ),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** The members with words after his message [asked], in order. */
    private fun answeredBy(conversation: Conversation, asked: String): List<Uuid?> =
        conversation.currentMessages
            .dropWhile { it.toText() != asked }
            .drop(1)
            .filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
            .map { it.speakerId }

    /** Sends [text], waits until the room has answered it and is done, and returns who answered. */
    private fun ask(rig: ChatEngineRig, id: Uuid, text: String): List<Uuid?> {
        rig.send(id, text)
        rig.awaitState(id, timeoutMs = 10_000) { c -> answeredBy(c, text).isNotEmpty() }
        return answeredBy(rig.awaitIdle(id, timeoutMs = 10_000), text)
    }

    @Test
    fun `the member he named reads the others as quoted lines, and the transcript keeps their own words`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, *spares())
        rig.provider.script(ownModel.modelId, reply("Alfama, still."))
        rig.provider.script(rexModel.modelId, reply("Baixa, still."))
        rig.provider.script(junoModel.modelId, reply("I like Baixa."))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val history = listOf(
            UIMessage.user("Where should we stay?"),
            said(host, "Alfama, for the views."),
            said(rex.id, "Baixa, near the trams."),
            RoomPass.marker(juno.id),
        )
        val id = room(rig, history, host = null) { listOf(rex.id, juno.id) }

        val asked = "@Juno which one do you like?"
        assertEquals("only the member he named answered", listOf<Uuid?>(juno.id), ask(rig, id, asked))

        // Juno's request: the others are quoted lines from his side, her own pass a note to her.
        val sent = rig.provider.requests.single { it.modelId == junoModel.modelId }.messages
        val wire = sent.joinToString("\n") { "${it.role}: ${it.toText()}" }
        assertTrue(wire, sent.any { it.role == MessageRole.USER && it.toText().contains("<msg from=\"Rex\">\nBaixa, near the trams.\n</msg>") })
        assertTrue(wire, sent.any { it.toText().contains("(you passed)") })
        assertFalse("Rex's words are never Juno's own: $wire", sent.any { it.role == MessageRole.ASSISTANT && it.toText().contains("Baixa, near the trams.") })
        assertFalse("nor the host's: $wire", sent.any { it.role == MessageRole.ASSISTANT && it.toText().contains("Alfama, for the views.") })

        // The saved transcript: every earlier message where it was, as it was written, and the new
        // reply under Juno's name.
        val saved = rig.persisted(id)!!.currentMessages
        val shown = saved.map { "${it.role}/${it.speakerId}/${it.toText()}" }.toString()
        assertEquals(shown, history.map { it.id }, saved.take(history.size).map { it.id })
        assertEquals(shown, history.map { it.toText() }, saved.take(history.size).map { it.toText() })
        assertEquals(shown, rex.id, saved[2].speakerId)
        assertTrue(shown, RoomPass.isMarker(saved[3]))
        assertFalse(shown, saved.any { it.toText().contains("<msg") })
        val answer = saved.single { it.toText() == "I like Baixa." }
        assertEquals(shown, juno.id, answer.speakerId)
        assertTrue(shown, saved.indexOf(answer) > saved.indexOfFirst { it.toText() == asked })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `naming the nameless member as the room shows it asks that member`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, *spares())
        rig.provider.script(ownModel.modelId, reply("Somewhere with a terrace."))
        rig.provider.script(rexModel.modelId, reply("The market hall."))
        rig.provider.script(junoModel.modelId, reply("Anywhere cheap."))
        // Rex hosts. The chat's own assistant has no name: the room shows it as "Default assistant".
        val id = room(rig, emptyList(), host = rex.id) { own -> listOf(own, juno.id) }
        val nameless = rig.service.getConversationFlow(id).value.assistantId

        assertEquals(listOf<Uuid?>(nameless), ask(rig, id, "@Default assistant, where should we eat?"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `after a language change the nameless member answers to its new name at once`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, *spares())
        rig.provider.script(rexModel.modelId, reply("The market hall."), reply("Still the market hall."))
        rig.provider.script(ownModel.modelId, reply("A terrace in Graça."))
        rig.provider.script(junoModel.modelId, reply("Anywhere cheap."))
        val id = room(rig, emptyList(), host = rex.id) { own -> listOf(own, juno.id) }
        val nameless = rig.service.getConversationFlow(id).value.assistantId

        // A round in English first: a name read only once would stay English after it.
        assertEquals(listOf<Uuid?>(rex.id), ask(rig, id, "@Rex where should we eat?"))

        // His phone now speaks Russian: the room shows the nameless member as "Ассистент по умолчанию".
        RuntimeEnvironment.setQualifiers("+ru")
        assertEquals(listOf<Uuid?>(nameless), ask(rig, id, "@Ассистент по умолчанию, а ты что скажешь?"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

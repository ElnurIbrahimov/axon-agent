package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B9b fix round 4: a lead's request headers (his proxy's key) follow it by reference, at request time
 * ([me.rerere.rikkahub.data.model.requestHeadersOf], where GenerationLoop builds the request). They
 * used to be copied into each crew member and stripped when a member was saved on another provider,
 * but a run's model is often picked after that, so the key still reached other providers:
 * - a seat that shares its lead's memory runs AS the lead on the seat's model;
 * - a sub-agent's `model_id` names any model;
 * - a room gives a member a model of its own ("Mix models");
 * - a member with no model follows the app's default model wherever it moves.
 * A copy also never followed a key he rotated on the lead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewRequestHeadersScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** His proxy's model (on the rig's own provider) and a model on a cloud provider. */
    private val proxyModel = Model(modelId = PROXY, displayName = "Proxy model", abilities = listOf(ModelAbility.TOOL))
    private val cloudModel = Model(modelId = CLOUD, displayName = "Cloud model", abilities = listOf(ModelAbility.TOOL))
    private val cloud = ProviderSetting.OpenAI(name = "Cloud", models = listOf(cloudModel))

    /** The lead's proxy key, the same key rotated, and a header of a member's own. */
    private val key = CustomHeader("X-Proxy-Key", "proxy-key")
    private val rotated = CustomHeader("X-Proxy-Key", "rotated-key")
    private val own = CustomHeader("X-Team", "red")

    private fun scout(model: Uuid?, headers: List<CustomHeader> = emptyList()) = Assistant(
        name = "Scout",
        roomRole = "looks things up",
        chatModelId = model,
        tags = listOf(CREW_MEMBERS_TAG_ID),
        enableMemory = false,
        customHeaders = headers,
    )

    private fun seatOf(member: Assistant, memory: String = "none") = SubAgentProfile(name = "Scout", linkedAssistantId = member.id, memory = memory)

    /**
     * The rig with his proxy (the rig's own provider) and the cloud. The current assistant is the lead,
     * on [leadModel] with the proxy key and [seat] on its crew; [others] beside it; the app's default
     * chat model is [defaultModel] (null: the rig's, on the proxy). The cloud's model answers
     * [cloudReplies] first, then like every model a reply that ends the turn.
     */
    private fun crewRig(
        member: Assistant,
        seat: SubAgentProfile,
        leadModel: Uuid? = proxyModel.id,
        defaultModel: Uuid? = null,
        others: List<Assistant> = emptyList(),
        cloudReplies: List<String> = emptyList(),
    ): ChatEngineRig = ChatEngineRig { s ->
        val proxy = s.providers.single() as ProviderSetting.OpenAI
        s.copy(
            providers = listOf(proxy.copy(models = proxy.models + proxyModel), cloud),
            chatModelId = defaultModel ?: s.chatModelId,
            assistants = s.assistants.map {
                if (it.id == s.assistantId) it.copy(name = "Lead", chatModelId = leadModel, customHeaders = listOf(key), subAgents = listOf(seat)) else it
            } + member + others,
        )
    }.also { made ->
        rig = made
        made.provider.script(CLOUD, *cloudReplies.map { reply(it) }.toTypedArray(), *spares())
        listOf(PROXY, MODEL_ID).forEach { model -> made.provider.script(model, *spares()) }
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun leadOf(rig: ChatEngineRig): Assistant = rig.settings.settingsFlow.value.assistants.single { it.name == "Lead" }

    /** The lead's helper run of [request], from a saved chat, waited out. */
    private fun dispatch(rig: ChatEngineRig, request: SubAgentRequest) {
        val chat = rig.newChat(
            listOf(UIMessage.user("Plan the trip"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("On it.")))),
        )
        val result = rig.drive(timeoutMs = 30_000) {
            rig.koin.get<SubAgentEngine>().dispatch(parentAssistantId = leadOf(rig).id.toString(), parentChatId = chat.toString(), request = request)
        }
        val run = (result as SubAgentEngine.DispatchResult.Ok).run
        assertEquals(run.error, SubAgentStatus.SUCCEEDED, run.status)
    }

    /** The headers of each streamed request to [model] that carried [text] (a run's or a chat's own turn). */
    private fun ChatEngineRig.turnHeaders(model: String, text: String): List<List<CustomHeader>> =
        provider.requests.filter { r -> r.streamed && r.modelId == model && r.messages.any { it.toText().contains(text) } }
            .map { it.headers }
            .also { assertTrue("no turn with \"$text\" went to $model: ${provider.requests.map { it.modelId }}", it.isNotEmpty()) }

    /** Every header any request to the cloud carried. */
    private fun ChatEngineRig.cloudHeaders(): List<CustomHeader> = provider.requests.filter { it.modelId == CLOUD }.flatMap { it.headers }

    @Test
    fun `a seat that shares its lead's memory runs as the lead on its own model, without the lead's key there`() {
        val scout = scout(cloudModel.id)
        val rig = crewRig(scout, seatOf(scout, memory = "shared"))

        dispatch(rig, SubAgentRequest(task = "Find the museum's hours", agentName = "Scout"))

        rig.turnHeaders(CLOUD, "Find the museum's hours")
        assertEquals("the lead's proxy key never goes to the cloud", emptyList<CustomHeader>(), rig.cloudHeaders())
    }

    @Test
    fun `a model_id on another provider takes neither the lead's key nor the assistant's own there`() {
        val scout = scout(proxyModel.id, headers = listOf(own))
        val rig = crewRig(scout, seatOf(scout))

        // A run of no seat runs as the lead; a seat's runs as its member, on the lead's provider.
        dispatch(rig, SubAgentRequest(task = "Check the weather", modelId = cloudModel.id.toString()))
        dispatch(rig, SubAgentRequest(task = "Check the trains", agentName = "Scout", modelId = cloudModel.id.toString()))

        rig.turnHeaders(CLOUD, "Check the weather")
        rig.turnHeaders(CLOUD, "Check the trains")
        assertEquals(emptyList<CustomHeader>(), rig.cloudHeaders())
    }

    @Test
    fun `members given room models on another provider speak there without the lead's key or their own`() {
        val scout = scout(proxyModel.id, headers = listOf(own))
        val rex = Assistant(name = "Rex", chatModelId = proxyModel.id, customHeaders = listOf(CustomHeader("X-Desk", "rex")))
        val rig = crewRig(scout, seatOf(scout), others = listOf(rex), cloudReplies = listOf("Rex again.", "Scout again."))
        val lead = leadOf(rig)
        fun said(who: Uuid, text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = who)
        val scoutSaid = said(scout.id, "Scout here.")
        val rexSaid = said(rex.id, "Rex here.")
        val id = rig.newChat(listOf(UIMessage.user("plan a trip"), said(lead.id, "Lead here."), scoutSaid, rexSaid))
        // "Mix models": each member on a model of the room's choosing.
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(scout.id, rex.id),
                    roomConfig = c.roomConfig.copy(models = mapOf(scout.id.toString() to cloudModel.id.toString(), rex.id.toString() to cloudModel.id.toString())),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.service.regenerateAtMessage(id, rexSaid)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Rex again." } }
        rig.awaitIdle(id)
        rig.service.regenerateAtMessage(id, scoutSaid)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Scout again." } }
        rig.awaitIdle(id)

        assertTrue(rig.provider.requests.count { it.streamed && it.modelId == CLOUD } >= 2)
        assertEquals("neither the lead's key nor a member's own header goes to the room's model", emptyList<CustomHeader>(), rig.cloudHeaders())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member with no model of its own follows the app's default to another provider without the lead's key`() {
        val scout = scout(model = null)
        // The app's default model is the cloud's; the lead stays on his proxy.
        val rig = crewRig(scout, seatOf(scout), defaultModel = cloudModel.id)

        dispatch(rig, SubAgentRequest(task = "Find a hotel", agentName = "Scout"))

        rig.turnHeaders(CLOUD, "Find a hotel")
        assertEquals(emptyList<CustomHeader>(), rig.cloudHeaders())

        // The default back on his proxy: the member runs there, with the lead's key, read as it is now.
        rig.drive { rig.settings.update { it.copy(chatModelId = proxyModel.id) } }
        rig.awaitValue { true.takeIf { rig.settings.settingsFlow.value.chatModelId == proxyModel.id } }
        dispatch(rig, SubAgentRequest(task = "Find a car", agentName = "Scout"))

        assertEquals(listOf(listOf(key)), rig.turnHeaders(PROXY, "Find a car").distinct())
    }

    @Test
    fun `a key rotated on the lead reaches its member's next request, though the member holds no copy`() {
        val scout = scout(proxyModel.id)
        val rig = crewRig(scout, seatOf(scout))

        dispatch(rig, SubAgentRequest(task = "Book a table", agentName = "Scout"))
        val leadId = leadOf(rig).id
        rig.drive { rig.settings.update { s -> s.copy(assistants = s.assistants.map { if (it.id == leadId) it.copy(customHeaders = listOf(rotated)) else it }) } }
        rig.awaitValue { true.takeIf { leadOf(rig).customHeaders == listOf(rotated) } }
        dispatch(rig, SubAgentRequest(task = "Book a cab", agentName = "Scout"))

        assertEquals(listOf(listOf(key)), rig.turnHeaders(PROXY, "Book a table").distinct())
        assertEquals(listOf(listOf(rotated)), rig.turnHeaders(PROXY, "Book a cab").distinct())
        assertEquals(emptyList<CustomHeader>(), rig.settings.settingsFlow.value.assistants.single { it.id == scout.id }.customHeaders)
    }

    @Test
    fun `a member on its lead's provider gets the lead's headers beside its own`() {
        val scout = scout(proxyModel.id, headers = listOf(own))
        val rig = crewRig(scout, seatOf(scout))

        dispatch(rig, SubAgentRequest(task = "Find a museum", agentName = "Scout"))

        assertEquals(listOf(listOf(own, key)), rig.turnHeaders(PROXY, "Find a museum").distinct())
    }

    @Test
    fun `a member on another provider gets none of its lead's headers, only its own`() {
        val scout = scout(cloudModel.id, headers = listOf(own))
        val rig = crewRig(scout, seatOf(scout))

        dispatch(rig, SubAgentRequest(task = "Find a park", agentName = "Scout"))

        assertEquals(listOf(listOf(own)), rig.turnHeaders(CLOUD, "Find a park").distinct())
        assertEquals(listOf(own), rig.cloudHeaders().distinct())
    }

    @Test
    fun `an ordinary chat on a model he picked sends the assistant's own headers, as before`() {
        val scout = scout(proxyModel.id)
        val rig = crewRig(scout, seatOf(scout))
        val id = rig.newChat()
        // He picks the cloud's model for this chat only.
        rig.drive { rig.service.updateConversationState(id) { it.copy(chatModelId = cloudModel.id) } }

        rig.send(id, "What's the weather")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(listOf(key)), rig.turnHeaders(CLOUD, "What's the weather").distinct())
    }

    private companion object {
        const val PROXY = "proxy-model"
        const val CLOUD = "cloud-model"
    }
}

package me.rerere.rikkahub.ui.pages.assistant.detail

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B9b fix rounds 3 and 4. The assistant pages save through [AssistantDetailVM.update], which only
 * mirrored a member's name and face onto its seats: a model picked on the lead's Basic page never
 * reached the members, so every helper stayed on the old model. Request headers are saved as he typed
 * them and never copied into a member: a lead's reach its members at request time
 * ([me.rerere.rikkahub.data.model.requestHeadersOf], CrewRequestHeadersScenarioTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantEditCrewTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val oldModel = Uuid.random()
    private val newModel = Uuid.random()
    private val cloudModel = Uuid.random()

    /** His own proxy (the lead's models) and a cloud provider. */
    private val proxy = ProviderSetting.OpenAI(
        name = "Home proxy",
        models = listOf(Model(modelId = "old", id = oldModel), Model(modelId = "new", id = newModel)),
    )
    private val cloud = ProviderSetting.OpenAI(name = "Cloud", models = listOf(Model(modelId = "cloud", id = cloudModel)))

    private val key = CustomHeader("X-Proxy-Key", "old-key")
    private val own = CustomHeader("X-Team", "red")

    /** Made with no model of its own: on the lead's model, with a header of his own and none of the lead's. */
    private val scout = Assistant(name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID), chatModelId = oldModel, customHeaders = listOf(own))
    private val lead = Assistant(
        name = "Lead",
        chatModelId = oldModel,
        customHeaders = listOf(key),
        subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)),
    )

    /** The rig's settings with the two providers, the lead and its member, and the page of [pageOf]. */
    private fun ChatEngineRig.page(pageOf: Assistant): AssistantDetailVM {
        runBlocking(Dispatchers.IO) {
            settings.update { it.copy(providers = it.providers + listOf(proxy, cloud), assistants = it.assistants + listOf(lead, scout)) }
        }
        return AssistantDetailVM(
            id = pageOf.id.toString(),
            settingsStore = settings,
            memoryRepository = koin.get(),
            chatService = service,
            filesManager = koin.get(),
            skillManager = koin.get(),
            workspaceRepository = koin.get(),
            conversationRepository = koin.get(),
            phoneLogDao = koin.get(),
        )
    }

    private fun ChatEngineRig.savedWhen(id: Uuid, saved: (Assistant) -> Boolean): Assistant =
        awaitValue(10_000, { "never saved: ${settings.settingsFlow.value.assistants.firstOrNull { it.id == id }}" }) {
            settings.settingsFlow.value.assistants.firstOrNull { it.id == id }?.takeIf(saved)
        }

    @Test
    fun `a model picked on the lead's Basic page reaches its member that ran on the old one`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = rig.page(lead)

        vm.update(lead.copy(chatModelId = newModel))

        val moved = rig.savedWhen(scout.id) { it.chatModelId != oldModel }
        assertEquals(newModel, moved.chatModelId)
        assertEquals("its headers stay its own", listOf(own), moved.customHeaders)
    }

    @Test
    fun `a key rotated on the lead's Request page is saved on the lead alone`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = rig.page(lead)
        val rotated = CustomHeader("X-Proxy-Key", "new-key")

        vm.update(lead.copy(customHeaders = listOf(rotated)))

        rig.savedWhen(lead.id) { it.customHeaders == listOf(rotated) }
        assertEquals("the member holds no copy to rotate", listOf(own), rig.settings.settingsFlow.value.assistants.single { it.id == scout.id }.customHeaders)
    }

    @Test
    fun `the member's own Chat model picker saves its model, its headers as they were`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = rig.page(scout)

        // What AssistantBasicPage's Chat model picker saves.
        vm.update(scout.copy(chatModelId = cloudModel))

        assertEquals(listOf(own), rig.savedWhen(scout.id) { it.chatModelId == cloudModel }.customHeaders)
    }

    private fun settings(vararg assistants: Assistant) = Settings(providers = listOf(proxy, cloud), assistants = assistants.toList())

    @Test
    fun `an edit of the lead's headers alone changes no member`() {
        val edited = lead.copy(customHeaders = listOf(CustomHeader("X-Proxy-Key", "new-key")))

        val after = assistantsAfterEdit(lead, edited, settings(lead, scout))

        assertEquals(edited, after.single { it.id == lead.id })
        assertEquals(scout, after.single { it.id == scout.id })
    }
}

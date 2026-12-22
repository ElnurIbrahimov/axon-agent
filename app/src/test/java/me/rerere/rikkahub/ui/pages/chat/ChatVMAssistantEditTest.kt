package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.forConversation
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * The composer saves the assistant it was shown, and in a chat with a model of its own that copy
 * carries the chat's model. Changing the thinking level there made that model the assistant's
 * default, so every other chat of the assistant switched to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatVMAssistantEditTest {

    private var rig: ChatEngineRig? = null
    private val viewModels = ViewModelStore()
    private val everyday = Model(modelId = "rig-everyday", displayName = "Everyday")
    private val pricey = Model(modelId = "rig-pricey", displayName = "Pricey")

    @After
    fun tearDown() {
        viewModels.clear()
        rig?.close()
    }

    private fun chat(rig: ChatEngineRig, id: Uuid): ChatVM = ViewModelProvider(
        viewModels,
        viewModelFactory {
            initializer {
                ChatVM(
                    id = id.toString(),
                    context = rig.app,
                    settingsStore = rig.settings,
                    conversationRepo = rig.repo,
                    chatService = rig.service,
                    updateChecker = rig.koin.get(),
                    filesManager = rig.koin.get(),
                    favoriteRepository = rig.koin.get(),
                    memoryRepository = rig.koin.get(),
                    draftStore = rig.koin.get(),
                    roomSeen = rig.koin.get(),
                    readingSpots = rig.koin.get(),
                    savedStateHandle = SavedStateHandle(),
                )
            }
        },
    )[ChatVM::class.java]

    /** The assistant's stored default after he picks a model for one chat and changes the thinking level there. */
    private fun defaultAfterEdit(default: Uuid?): Uuid? {
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + everyday + pricey) },
                assistants = s.assistants.map { it.copy(chatModelId = default) },
            )
        }.also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hello"), UIMessage.assistant("Hi.")))
        val vm = chat(rig, id)
        vm.setChatModel(pricey)
        rig.awaitState(id) { it.chatModelId == pricey.id }

        // What the screen shows, and hands back with the one thing he changed.
        val shown = rig.settings.settingsFlow.value.forConversation(vm.conversation.value.chatModelId).getCurrentAssistant()
        assertEquals("the screen shows this chat's model", pricey.id, shown.chatModelId)
        vm.updateAssistant(shown.copy(reasoningLevel = ReasoningLevel.HIGH))

        val saved = rig.awaitValue {
            rig.settings.settingsFlow.value.getCurrentAssistant().takeIf { it.reasoningLevel == ReasoningLevel.HIGH }
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
        return saved.chatModelId
    }

    @Test
    fun `a thinking level changed in a chat leaves the assistant's default model alone`() {
        assertEquals(everyday.id, defaultAfterEdit(default = everyday.id))
    }

    @Test
    fun `an assistant on the global default stays on it`() {
        assertNull(defaultAfterEdit(default = null))
    }
}

package me.rerere.rikkahub.ui.pages.assistant

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The assistant screen wrote back its own copy of the settings: a chat locked elsewhere
 * meanwhile (the lock is a settings field) came unlocked when an assistant was added, copied
 * or deleted. Its writes now apply to the latest stored settings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantSettingsSnapshotTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun `adding an assistant keeps a chat locked meanwhile`() {
        val vm = AssistantVM(rig.settings, rig.koin.get(), rig.koin.get(), rig.koin.get(), rig.koin.get())
        idle()
        assertFalse("the screen has the stored settings", vm.settings.value.init)

        // Locked from elsewhere (LockedChats writes off the main thread): the screen's copy only
        // catches up on its next main-thread turn.
        runBlocking(kotlinx.coroutines.Dispatchers.IO) { rig.settings.update { it.copy(lockedChatIds = listOf("chat-1")) } }
        vm.addAssistant(Assistant(name = "New"))
        idle()

        val stored = rig.settings.settingsFlow.value
        assertEquals(listOf("chat-1"), stored.lockedChatIds)
        assertEquals(1, stored.assistants.count { it.name == "New" })
    }
}

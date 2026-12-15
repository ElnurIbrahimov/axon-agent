package me.rerere.rikkahub.ui.pages.assistant

import android.app.Application
import android.os.Looper
import java.time.Duration
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Deleting an assistant deleted its chats and memories at once, with no way back. It is now
 * hidden for 10 s with an Undo; its data goes only when the window ends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantDeleteUndoTest {

    private lateinit var rig: ChatEngineRig
    private val helper = Assistant(name = "Helper")

    @Before
    fun setUp() {
        rig = ChatEngineRig()
        rig.drive {
            rig.settings.update { it.copy(assistants = it.assistants + helper) }
            memories().addMemory(helper.id.toString(), "Helper knows the garden plan")
        }
    }

    @After
    fun tearDown() = rig.close()

    private fun memories(): MemoryRepository = rig.koin.get()

    private fun vm() = AssistantVM(rig.settings, rig.koin.get(), rig.koin.get(), rig.koin.get(), rig.koin.get())

    private fun listed() = rig.settings.settingsFlow.value.assistants.any { it.id == helper.id }

    @Test
    fun `undo within the window brings the assistant back with its memories`() {
        val vm = vm()
        vm.removeAssistant(helper)
        rig.drive { while (listed()) delay(10) }

        vm.undoRemoveAssistant(helper.id)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        rig.drive { while (!listed()) delay(10) }

        val kept = rig.drive { memories().getMemoriesOfAssistant(helper.id.toString()) }
        assertEquals(listOf("Helper knows the garden plan"), kept.map { it.content })
    }

    @Test
    fun `without undo the memories go when the window ends`() {
        vm().removeAssistant(helper)
        rig.drive { while (listed()) delay(10) }
        assertEquals(1, rig.drive { memories().getMemoriesOfAssistant(helper.id.toString()) }.size)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        val left = rig.drive {
            while (memories().getMemoriesOfAssistant(helper.id.toString()).isNotEmpty()) delay(10)
            memories().getMemoriesOfAssistant(helper.id.toString())
        }
        assertTrue(left.isEmpty())
        assertFalse(listed())
    }
}

package me.rerere.rikkahub.data.files

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.chat.ChatDraftStore
import me.rerere.rikkahub.service.PersistedChatInput
import me.rerere.rikkahub.service.PersistedQueuedMessage
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [filesInUse] is the one definition of "in use" that Files → Clean and the web companion's
 * draft-attachment delete share (W6). It must see a file named by a saved chat, by the settings,
 * by a composer draft and by a message kept queued across a restart. (This replaces the source pin
 * that Clean reads the kept queued messages.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilesInUseTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun upload(name: String) = "file:///data/user/0/me.rerere.rikkahub/files/upload/$name"

    @Test
    fun `chats, settings, drafts and kept queued messages all keep their files`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.newChat(
            listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(upload("in-chat.png"))))),
        )
        val drafts = rig.koin.get<ChatDraftStore>()
        val inUse = rig.drive {
            rig.settings.update { settings ->
                settings.copy(assistants = settings.assistants.map { it.copy(background = upload("background.png")) })
            }
            drafts.save("draft-chat", "look", listOf(UIMessagePart.Image(upload("in-draft.png"))))
            rig.queuedInput.put(
                "queued-chat",
                PersistedChatInput(
                    messages = listOf(
                        PersistedQueuedMessage(parts = listOf("""{"type":"image","url":"${upload("queued.png")}"}""")),
                    ),
                ),
            )
            filesInUse(rig.repo, rig.settings, drafts, rig.queuedInput)
        }

        for (name in listOf("in-chat.png", "background.png", "in-draft.png", "queued.png")) {
            assertTrue("$name must count as in use: $inUse", name in inUse)
        }
        assertFalse("nothing names unused.png", "unused.png" in inUse)
    }
}

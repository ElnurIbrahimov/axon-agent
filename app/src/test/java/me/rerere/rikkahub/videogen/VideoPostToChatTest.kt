package me.rerere.rikkahub.videogen

import android.app.Application
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.ChatBinNote
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * X4: a finished video is posted into the chat that asked for it, as a Video part, once (a rerun
 * of the poll after a stop posts nothing more), and never into a chat he deleted meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VideoPostToChatTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun video(rig: ChatEngineRig): File =
        File(File(org.robolectric.RuntimeEnvironment.getApplication().filesDir, "videos").apply { mkdirs() }, "video_abc_1.mp4").apply { writeBytes(byteArrayOf(0, 0, 0, 24)) }

    private fun videosIn(rig: ChatEngineRig, id: kotlin.uuid.Uuid): List<UIMessagePart.Video> =
        rig.service.peekConversationState(id)?.currentMessages.orEmpty().flatMap { it.parts.filterIsInstance<UIMessagePart.Video>() }

    @Test
    fun `the finished video lands in the chat that asked for it, once`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("Make a video of a fox"), UIMessage.assistant("Started it.")))
        val file = video(rig)

        rig.drive { postVideoToChat(rig.service, rig.repo, id, "a fox in the snow", file, replyWaitMs = 1_000) }
        rig.drive { postVideoToChat(rig.service, rig.repo, id, "a fox in the snow", file, replyWaitMs = 1_000) }

        val posted = videosIn(rig, id)
        assertEquals(listOf(android.net.Uri.fromFile(file).toString()), posted.map { it.url })
        val saved = rig.persisted(id)!!.currentMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Video>() }
        assertEquals("it is saved with the chat", 1, saved.size)
    }

    /**
     * Wave 2 (Z1-C m9): a video that finishes while a reply is still streaming past the wait used to
     * be appended mid-stream, and the reply's final save dropped it. It now lands after that save.
     */
    @Test
    fun `a video that lands while a reply streams survives the reply's final save`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(ChatEngineRig.MODEL_ID, me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(UIMessage.user("Make a video of a fox"), UIMessage.assistant("Started it.")))
        rig.send(id, "and a poem?")
        val gate = rig.provider.gate(ChatEngineRig.MODEL_ID, 1)
        rig.awaitGate(gate)
        val file = video(rig)

        // The wait runs out while the reply is still being written.
        rig.drive { postVideoToChat(rig.service, rig.repo, id, "a fox in the snow", file, replyWaitMs = 50) }
        gate.release()
        rig.awaitIdle(id)

        val saved = rig.awaitValue {
            rig.persisted(id)?.currentMessages?.takeIf { messages -> messages.any { m -> m.parts.any { it is UIMessagePart.Video } } }
        }
        assertEquals(1, saved.flatMap { it.parts.filterIsInstance<UIMessagePart.Video>() }.size)
        assertTrue("the reply is kept too: ${saved.map { it.toText() }}", saved.any { it.toText() == "Hello world" })
        assertTrue("the video comes after the reply", saved.last().parts.any { it is UIMessagePart.Video })
    }

    @Test
    fun `a chat deleted before the video finished gets nothing`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("Make a video of a fox"), UIMessage.assistant("Started it.")))
        rig.drive { rig.service.deleteConversation(rig.service.getConversationFlow(id).value, ChatBinNote(me.rerere.rikkahub.data.db.entity.ChatBinReason.DELETED, "Aura")) }

        rig.drive { postVideoToChat(rig.service, rig.repo, id, "a fox in the snow", video(rig), replyWaitMs = 1_000) }

        assertTrue(videosIn(rig, id).isEmpty())
        assertNull(rig.persisted(id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

package me.rerere.rikkahub.web.routes

import android.app.Application
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W4 - "Regenerate" from the browser read the in-memory session without loading it. A chat the
 * phone had not opened lately (its session evicted while idle) is an empty placeholder there, so
 * the message read as missing and the browser got 404 until the chat was opened on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebRegenerateHydrationTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `regenerate finds its message in a chat whose session was evicted`() {
        val rig = ChatEngineRig().also { rig = it }
        val question = UIMessage.user("What is 2+2?")
        val reply = UIMessage.assistant("4")
        val id = rig.newChat(listOf(question, reply))
        assertEquals(2, rig.persisted(id)?.currentMessages?.size)
        rig.service.dropSession(id)

        val target = rig.drive { webRegenerateTarget(rig.service, id, reply.id) }

        assertNotNull("the saved reply must be found", target)
        assertEquals(reply.id, target?.id)
    }

    @Test
    fun `a message that is not in the chat is still not found`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hi")))
        rig.service.dropSession(id)

        assertNull(rig.drive { webRegenerateTarget(rig.service, id, UIMessage.user("other").id) })
    }
}

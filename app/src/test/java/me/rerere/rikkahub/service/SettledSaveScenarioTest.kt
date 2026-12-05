package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.dropMidway
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply that Continue or a resume after a dropped connection finished is saved as finished. The
 * last save of those paths ran inside the job that wrote the reply, so it went through the stream
 * save, which marks a reply still being written "interrupted": reopened later, the finished answer
 * said "Stopped - the app closed before this reply finished" and offered a paid Continue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettledSaveScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a reply Continue finished is saved without a stop mark`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply(" and the rest."))
        val cut = UIMessage.assistant("The first half").copy(stopReason = "truncated")
        val id = rig.newChat(listOf(UIMessage.user("q"), cut))

        rig.drive { rig.service.continueAtMessage(id, cut) }
        rig.awaitIdle(id)

        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("The first half and the rest.", saved.toText())
        assertNull("the finished reply is saved as finished", saved.stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a Continue that fails before writing anything keeps its reply marked`() {
        // The provider is switched off, so the continuation throws before any request.
        val rig = ChatEngineRig { s ->
            s.copy(providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(enabled = false) })
        }.also { rig = it }
        val cut = UIMessage.assistant("The first half").copy(stopReason = "truncated")
        val id = rig.newChat(listOf(UIMessage.user("q"), cut))

        rig.drive { rig.service.continueAtMessage(id, cut) }
        rig.awaitIdle(id)

        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("The first half", saved.toText())
        assertNotNull("the half reply still offers Continue", saved.stopReason)
        assertTrue("nothing was sent", rig.provider.requests.isEmpty())
    }

    @Test
    fun `a reply resumed after a dropped connection is saved without a stop mark`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, dropMidway("Hello world"), reply(" world"))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("Hello world", saved.toText())
        assertNull("the resumed reply is saved as finished", saved.stopReason)
        assertEquals("one request, one resume", 2, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

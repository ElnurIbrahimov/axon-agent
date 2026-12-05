package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.dropMidway
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A turn's retries (the failover to a fallback model, the resume after a dropped connection, the
 * reflection retry) each re-enter the turn. A re-entry that left out another's counter reset it:
 * the resume went back to the first model of the chain, so A down -> B -> B drops -> resume on A
 * -> failover to B ... was bounded only by the turn's time limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReentryCountersScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val fallback = Model(modelId = "rig-fallback", displayName = "Fallback", abilities = listOf(ModelAbility.TOOL))

    @Test
    fun `a resume after a failover stays on the fallback model`() {
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fallback) },
                assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(fallback.id)) },
            )
        }.also { rig = it }
        val down = ProviderRetriesExhaustedException("gave up", HttpException("unavailable", statusCode = 503))
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, dropMidway("Hello world"), reply(" world"))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "down, then the fallback, then the fallback again for the resume",
            listOf(MODEL_ID, fallback.modelId, fallback.modelId),
            rig.provider.requests.map { it.modelId },
        )
        assertEquals("Hello world", rig.persisted(id)!!.currentMessages.last().toText())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}

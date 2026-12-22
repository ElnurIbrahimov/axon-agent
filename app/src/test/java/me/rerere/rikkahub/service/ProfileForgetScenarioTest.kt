package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The daily "About the user" build after a delete. It is told what he deleted (no memory contradicts
 * a deleted fact, so the model used to keep it), also in a pool too small for a build of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProfileForgetScenarioTest {

    private var rig: ChatEngineRig? = null
    private val pool = MemoryRepository.GLOBAL_MEMORY_ID

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun rig() = ChatEngineRig(
        configure = { s ->
            s.copy(
                fastModelId = s.chatModelId,
                memoryExtractionEnabled = false,
                assistants = s.assistants.map { it.copy(enableMemory = true, useGlobalMemory = true) },
            )
        },
    ).also { rig = it }

    private val ChatEngineRig.memories: MemoryRepository get() = koin.get()

    /** The build the daily upkeep and "Refresh now" run. */
    private fun ChatEngineRig.build() {
        // Deletes and builds are told apart by the millisecond.
        Thread.sleep(5)
        drive(timeoutMs = 30_000) { service.refreshUserProfile(settings.settingsFlow.value.assistants.first().id) }
        Thread.sleep(5)
    }

    private fun ChatEngineRig.profile(): String? = drive { memories.getUserProfile(pool)?.content }

    @Test
    fun `the build is told what was deleted, once, also below five memories`() {
        val rig = rig()
        val moving = rig.drive {
            rig.memories.addMemory(pool, "User speaks three languages")
            val row = rig.memories.addMemory(pool, "User is moving to Munich")
            // Other words than the memory's: only the model can tell.
            rig.memories.setUserProfile(pool, "Speaks three languages. Relocating to Bavaria.")
            row.id
        }
        rig.build()
        assertTrue("two memories, nothing deleted: no build", rig.provider.requests.isEmpty())

        rig.drive { rig.memories.deleteMemory(moving) }
        assertEquals("Speaks three languages. Relocating to Bavaria.", rig.profile())
        rig.provider.script(MODEL_ID, reply("Speaks three languages."))
        rig.build()

        val prompt = rig.provider.requests.single().messages.single().toText()
        assertTrue(prompt, prompt.contains("The user deleted these. Take them out, and anything that only repeats them:\n- User is moving to Munich"))
        assertEquals("Speaks three languages.", rig.profile())
        assertNotNull("chats that hold the old text are told", rig.drive { rig.memories.profileForgotAt(pool) })

        rig.build()
        assertEquals("told once: the next night makes no call", 1, rig.provider.requests.size)
    }

    @Test
    fun `an answer that keeps the deleted fact is stored without it`() {
        val rig = rig()
        rig.drive {
            rig.memories.addMemory(pool, "User speaks three languages")
            val row = rig.memories.addMemory(pool, "User is moving to Munich")
            rig.memories.setUserProfile(pool, "Speaks three languages. Is moving to Munich.")
            rig.memories.deleteMemory(row.id)
        }
        rig.provider.script(MODEL_ID, reply("Speaks three languages. Is moving to Munich soon."))
        rig.build()

        assertEquals("Speaks three languages.", rig.profile())
    }

    @Test
    fun `with no memories left a profile the build wrote is cleared without a call`() {
        val rig = rig()
        rig.drive {
            val row = rig.memories.addMemory(pool, "User is moving to Munich")
            rig.memories.setUserProfile(pool, "Is moving to Munich.")
            rig.memories.setUserProfile(pool, "Is moving to Munich. Likes the mountains there.", reason = "synthesis")
            rig.memories.deleteMemory(row.id)
        }
        assertEquals("Likes the mountains there.", rig.profile())
        rig.build()

        assertNull(rig.profile())
        assertTrue(rig.provider.requests.isEmpty())
    }

    @Test
    fun `a profile he wrote himself is never cleared`() {
        val rig = rig()
        rig.drive {
            // Written once and never edited: no revision says whose it is.
            rig.memories.setUserProfile(pool, "Call me Sam. I work nights.")
            val row = rig.memories.addMemory(pool, "User asked about the weather in Ganja")
            rig.memories.deleteMemory(row.id)
        }
        rig.build()

        assertEquals("Call me Sam. I work nights.", rig.profile())
        assertTrue(rig.provider.requests.isEmpty())
    }

    @Test
    fun `an answer that says only the deleted fact clears nothing`() {
        val rig = rig()
        rig.drive {
            rig.memories.setUserProfile(pool, "Call me Sam. Is moving to Munich.")
            rig.memories.addMemory(pool, "User plays the violin")
            val row = rig.memories.addMemory(pool, "User is moving to Munich")
            rig.memories.deleteMemory(row.id)
        }
        rig.provider.script(MODEL_ID, reply("Is moving to Munich."))
        rig.build()

        assertEquals("Call me Sam.", rig.profile())
        assertEquals(1, rig.provider.requests.size)
    }

    @Test
    fun `what he wrote into a built profile by hand is not cleared`() {
        val rig = rig()
        rig.drive {
            val row = rig.memories.addMemory(pool, "User is moving to Munich")
            rig.memories.setUserProfile(pool, "Moving.")
            rig.memories.setUserProfile(pool, "Is moving to Munich.", reason = "synthesis")
            rig.memories.setUserProfile(pool, "Is moving to Munich. Call me Sam.")
            rig.memories.deleteMemory(row.id)
        }
        rig.build()

        assertEquals("Call me Sam.", rig.profile())
        assertFalse("and no call was made", rig.provider.requests.isNotEmpty())
    }
}

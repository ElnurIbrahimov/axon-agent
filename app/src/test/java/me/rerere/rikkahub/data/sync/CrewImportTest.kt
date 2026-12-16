package me.rerere.rikkahub.data.sync

import android.app.Application
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

/**
 * B7a, MIG-6: importing an assistant from a backup brings its crew along. Its seats run as their
 * crew members; imported alone, it arrived with seats that pointed at nobody.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewImportTest {

    private val rig = ChatEngineRig()

    @After
    fun tearDown() {
        LockedChats.resetForTest()
        rig.close()
    }

    private val member = Assistant(id = Uuid.parse("70000000-0000-4000-8000-000000000001"), name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))
    private val lead = Assistant(
        id = Uuid.parse("70000000-0000-4000-8000-000000000002"),
        name = "Axon",
        subAgents = listOf(SubAgentProfile(id = Uuid.parse("70000000-0000-4000-8000-000000000003"), name = "Scout", linkedAssistantId = member.id)),
    )
    private val otherMember = Assistant(id = Uuid.parse("70000000-0000-4000-8000-000000000004"), name = "Critic", tags = listOf(CREW_MEMBERS_TAG_ID))
    private val other = Assistant(
        id = Uuid.parse("70000000-0000-4000-8000-000000000005"),
        name = "Other",
        subAgents = listOf(SubAgentProfile(id = Uuid.parse("70000000-0000-4000-8000-000000000006"), name = "Critic", linkedAssistantId = otherMember.id)),
    )

    private fun archive(vararg assistants: Assistant): File {
        val settings = JsonObject(
            mapOf("assistants" to JsonInstant.parseToJsonElement(JsonInstant.encodeToString(ListSerializer(Assistant.serializer()), assistants.toList())) as JsonArray),
        )
        val file = File.createTempFile("crew-", ".zip", rig.app.cacheDir)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("settings.json"))
            zip.write(settings.toString().toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun browser() = BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings)

    @Test
    fun `an imported lead brings its crew members, and only its own`() {
        val file = archive(lead, member, other, otherMember)

        val added = rig.drive { browser().importAssistants(file, setOf(lead.id.toString())) }

        assertEquals(2, added)
        val now = rig.drive { rig.settings.settingsFlowRaw.first() }
        val ids = now.assistants.map { it.id }
        assertTrue(lead.id in ids && member.id in ids)
        assertFalse("another lead's crew stays out", other.id in ids || otherMember.id in ids)
        assertTrue("the member is in the hidden group", now.assistants.single { it.id == member.id }.isCrewMember())
        assertEquals(member.id, now.assistants.single { it.id == lead.id }.subAgents.single().linkedAssistantId)
        assertTrue(now.assistantTags.any { it.id == CREW_MEMBERS_TAG_ID })
    }

    @Test
    fun `a member already here is not added twice, the rest of the crew comes`() {
        val second = Assistant(id = Uuid.parse("70000000-0000-4000-8000-000000000007"), name = "Critic", tags = listOf(CREW_MEMBERS_TAG_ID))
        val twoSeats = lead.copy(
            subAgents = lead.subAgents + SubAgentProfile(id = Uuid.parse("70000000-0000-4000-8000-000000000008"), name = "Critic", linkedAssistantId = second.id),
        )
        rig.drive { rig.settings.update { it.copy(assistants = it.assistants + member) } }

        val added = rig.drive { browser().importAssistants(archive(twoSeats, member, second), setOf(lead.id.toString())) }

        assertEquals("the lead and the member not here yet", 2, added)
        val now = rig.drive { rig.settings.settingsFlowRaw.first() }
        assertEquals(1, now.assistants.count { it.id == member.id })
        assertEquals(1, now.assistants.count { it.id == second.id })
    }

    @Test
    fun `the import list offers no crew members, they come with their lead`() {
        // The app loads the lock list at start; inspect waits for it (LockedChats.awaitLoaded).
        LockedChats.replace(emptySet())
        val listed = rig.drive { browser().inspect(archive(lead, member, other, otherMember)) }.assistants

        assertEquals(listOf(lead.id.toString(), other.id.toString()), listed.map { it.id })
    }
}

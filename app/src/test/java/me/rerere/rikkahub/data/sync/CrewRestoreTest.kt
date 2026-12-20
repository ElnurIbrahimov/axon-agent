package me.rerere.rikkahub.data.sync

import android.app.Application
import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkahub.data.datastore.CrewIdentityMigration
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher
import me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.data.model.requestHeadersOf
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SecretRedaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import kotlin.uuid.Uuid

/**
 * B7a, MIG-5: restoring a backup made before crews. The fixture is a settings document in the
 * 2026-11-24 (Team batch 4) format: rosters with unlinked seats, a shared library, a linked seat,
 * credentials in a header and a provider. Restore stages it through the same code a real restore
 * runs (restorableSettingsJson, the credential merge, then the crew step).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewRestoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val keys = SecretKeyProvider { key }
    private val seal: (ByteArray) -> ByteArray = { PrefsFileCipher.wrap(it, keys) }

    private val axon = Uuid.parse("a1c0ffee-0000-4000-8000-000000000001")
    private val planner = Uuid.parse("a1c0ffee-0000-4000-8000-000000000002")
    private val plain = Uuid.parse("a1c0ffee-0000-4000-8000-000000000003")
    private val scout = Uuid.parse("5c0a7e11-0000-4000-8000-000000000001")
    private val critic = Uuid.parse("5c0a7e11-0000-4000-8000-000000000002")
    private val linkedSeat = Uuid.parse("5c0a7e11-0000-4000-8000-000000000003")
    private val writer = Uuid.parse("5c0a7e11-0000-4000-8000-000000000004")
    private val libraryScout = Uuid.parse("5c0a7e11-0000-4000-8000-000000000005")
    private val scoutModel = Uuid.parse("7d3f1c20-8a41-4c6e-9b52-0e1f2a3b4c5e")

    private fun fixture(): String =
        requireNotNull(javaClass.classLoader?.getResource("crew/settings-2026-11-24.json")) { "fixture missing" }.readBytes().toString(Charsets.UTF_8)

    private fun decodedFixture(): Settings = JsonInstant.decodeFromString(Settings.serializer(), restorableSettingsJson(fixture(), archiveHasManifest = false))

    /** Stages [document] as an archive with or without a manifest carries it, and opens what was staged. */
    private fun stage(document: String, asSecrets: Boolean, live: Settings, hasManifest: Boolean = false): Settings {
        val staging = temp.newFolder()
        File(staging, if (asSecrets) "secrets.json" else "settings.json").writeText(document)
        assertNull(stagePendingSettings(staging, JsonInstant, archiveHasManifest = hasManifest, live = live, seal = seal))
        val staged = String(PrefsFileCipher.unwrap(File(staging, "settings.json").readBytes(), keys), Charsets.UTF_8)
        return JsonInstant.decodeFromString(Settings.serializer(), staged)
    }

    private fun Settings.byId(id: Uuid?): Assistant = assistants.single { it.id == id }

    /** His phone now: the same assistants, with the real header value, before any crew existed. */
    private fun livePhone(): Settings {
        val old = decodedFixture()
        return old.copy(
            assistants = old.assistants.map { a ->
                if (a.id == axon) a.copy(customHeaders = listOf(CustomHeader("X-Api-Key", "live-header-value"))) else a
            },
        )
    }

    @Test
    fun `an archive from before crews restores as crews`() {
        val restored = stage(fixture(), asSecrets = true, live = livePhone())

        assertEquals(listOf(scout, critic, writer), restored.byId(axon).subAgents.map { it.id })
        assertEquals(
            "each seat runs as its own member, cloned from its lead",
            listOf(scout, critic, writer).map { CrewIds.member(axon.toString(), it) },
            restored.byId(axon).subAgents.map { it.linkedAssistantId },
        )
        assertEquals("the library's SCOUT is shadowed by Axon's own Scout", 3, restored.byId(axon).subAgents.size)
        assertEquals(
            "a lead with Sub-agents on takes the whole library",
            listOf(writer, libraryScout).map { CrewIds.member(planner.toString(), it) },
            restored.byId(planner).subAgents.map { it.linkedAssistantId },
        )
        assertEquals("a linked seat is left as it was", planner, restored.byId(plain).subAgents.single { it.id == linkedSeat }.linkedAssistantId)
        assertTrue("the library is gone", restored.subAgents.isEmpty())
        val members = restored.assistants.filter { it.isCrewMember() }
        assertEquals(5, members.size)
        assertTrue(restored.assistantTags.any { it.id == CREW_MEMBERS_TAG_ID })

        val scoutSeat = restored.byId(axon).subAgents.first()
        val scoutMember = restored.byId(scoutSeat.linkedAssistantId)
        assertEquals("You are Scout. Find primary sources and quote them.", scoutMember.systemPrompt)
        assertEquals(scoutModel, scoutMember.chatModelId)
        assertEquals(Avatar.Emoji("🔭"), scoutMember.avatar)
        assertEquals(listOf("Skip SEO blogs", "Quote the page, not a summary of it"), scoutSeat.lessons)
        assertEquals("none", scoutSeat.memory)
        assertEquals("shared", restored.byId(axon).subAgents[1].memory)
        assertFalse("a member is not a lead", members.any { it.subAgents.isNotEmpty() })
    }

    @Test
    fun `a redacted archive's members hold no copy of a header, and their requests carry the lead's live value`() {
        val redacted = redactSettingsJsonForBackup(JsonInstant, fixture())
        assertTrue("the archive is masked", SecretRedaction.MASK in redacted)

        val restored = stage(redacted, asSecrets = false, live = livePhone())

        val expected = listOf(CustomHeader("X-Api-Key", "live-header-value"))
        assertEquals(expected, restored.byId(axon).customHeaders)
        restored.byId(axon).subAgents.forEach { seat ->
            val member = restored.byId(seat.linkedAssistantId)
            assertEquals("${seat.name}'s member holds none", emptyList<CustomHeader>(), member.customHeaders)
            // B9b fix round 4: the lead's headers reach its members by reference, at request time.
            val provider = restored.findModelById(member.chatModelId ?: restored.chatModelId)!!.findProvider(restored.providers)!!.id
            assertEquals("${seat.name}'s requests", expected, restored.requestHeadersOf(member, provider, delegated = true))
        }
    }

    @Test
    fun `restoring an old archive over a migrated phone keeps every member's id`() {
        val migratedPhone = CrewIdentityMigration.apply(livePhone())
        val before = migratedPhone.assistants.filter { it.isCrewMember() }.map { it.id }

        val restored = stage(fixture(), asSecrets = true, live = migratedPhone)

        assertEquals(before, restored.assistants.filter { it.isCrewMember() }.map { it.id })
        assertEquals("no member twice", restored.assistants.size, restored.assistants.map { it.id }.toSet().size)
    }

    @Test
    fun `an archive with a manifest (as real 2026-11 backups carry) restores as crews too`() {
        // With a manifest the old-format JSON steps are skipped: the crew step must not depend on them.
        for (asSecrets in listOf(true, false)) {
            val document = if (asSecrets) fixture() else redactSettingsJsonForBackup(JsonInstant, fixture())

            val restored = stage(document, asSecrets = asSecrets, live = livePhone(), hasManifest = true)

            assertEquals(
                "secrets=$asSecrets",
                listOf(scout, critic, writer).map { CrewIds.member(axon.toString(), it) },
                restored.byId(axon).subAgents.map { it.linkedAssistantId },
            )
            assertEquals(5, restored.assistants.count { it.isCrewMember() })
            assertTrue(restored.subAgents.isEmpty())
        }
    }

    @Test
    fun `the staged settings need no second pass`() {
        val restored = stage(fixture(), asSecrets = true, live = livePhone())
        assertEquals(restored, CrewIdentityMigration.apply(restored))
    }
}

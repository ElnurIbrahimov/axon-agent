package me.rerere.rikkahub.ui.components.subagent

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.datastore.CrewIdentityMigration
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.room.TeamProofRow
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B7c - transcripts written before the crew still read as they did. A finished team card names a
 * shared-library agent by its old id: the library is gone (its entries became seats), so its face
 * is found through its new seat. An old crew task's proof row and an old pass chip still draw.
 * The settings are the hand-built 2026-11-24 fixture (B7a); the message JSON is in the stored shape.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CrewOldTranscriptTest {

    @get:Rule
    val compose = createComposeRule()

    private fun migratedFixture(): Settings {
        val json = requireNotNull(javaClass.classLoader?.getResource("crew/settings-2026-11-24.json")) { "fixture missing" }
            .readBytes().toString(Charsets.UTF_8)
        return CrewIdentityMigration.apply(JsonInstant.decodeFromString(Settings.serializer(), json))
    }

    @Test
    fun `a library agent named in an old team card is found through its new seat`() {
        val settings = migratedFixture()
        // "Plain" (no crew helpers) is the chat's assistant: the agent is on another lead's crew now.
        val plain = settings.assistants.first { it.name == "Plain" }
        val writerId = "5c0a7e11-0000-4000-8000-000000000004"

        // The lookup every card, approval and log draws through (SubAgentTeamCard, SubAgentLog).
        val face = settings.crewFace("Writer", writerId, plain.subAgents, dark = false)

        assertEquals("its old emoji still picks its look", "✍️", face.emoji)
        val seat = settings.everySeat().first { it.id.toString() == writerId }
        assertEquals("its seat's colour", kilnFor(seat, "Writer"), face.ink.kiln)
        // By name alone (an approval card names it) it is found the same way.
        assertEquals("✍️", settings.crewFace("Writer", null, plain.subAgents, dark = false).emoji)
        assertNull("the library itself is empty", settings.subAgents.firstOrNull())
    }

    @Test
    fun `an old crew task's proof row still reads`() {
        val report = JsonInstant.decodeFromString(
            UIMessageAnnotation.serializer(),
            """{"type":"team_report","taskId":"5f2c1a9d0b3e","goal":"Compare three hotels",""" +
                """"proofs":[{"ref":"1a1b2c","title":"Prices","by":"Rex","verdict":"verified","tools":["search_web"]},""" +
                """{"ref":"2b3c4d","title":"Reviews","by":"Vera","verdict":"unverified"}]}""",
        ) as UIMessageAnnotation.TeamReport
        compose.setContent { MaterialTheme { TeamProofRow(report) } }

        compose.onNodeWithText("Backed by a tool result: 1/2").assertExists()
        compose.onNodeWithText("#1a1b2c verified · Rex", substring = true).assertExists()
    }

    @Test
    fun `an old pass chip still reads`() {
        val rex = Assistant(id = Uuid.parse("bbbbbbbb-0000-4000-8000-000000000002"), name = "Rex")
        val marker = JsonInstant.decodeFromString(
            UIMessage.serializer(),
            """{"id":"cccccccc-0000-4000-8000-000000000003","role":"assistant","parts":[],"annotations":[],""" +
                """"createdAt":"2026-11-20T10:15:00","speakerId":"${rex.id}","stopReason":"room_passed"}""",
        )
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides Settings.dummy()) {
                MaterialTheme {
                    ChatMessage(
                        node = MessageNode(messages = listOf(marker)),
                        assistant = rex,
                        onFork = {},
                        onRegenerate = {},
                        onEdit = {},
                        onShare = {},
                        onDelete = {},
                        onUpdate = {},
                    )
                }
            }
        }

        compose.onNodeWithText("Rex passed").assertExists()
    }
}

package me.rerere.rikkahub.service

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.data.telegram.telegramUsername
import me.rerere.rikkahub.service.TelegramBotService.Companion.RejectedSender
import me.rerere.rikkahub.service.TelegramBotService.Companion.RejectedSenderLog
import me.rerere.rikkahub.ui.pages.setting.RejectedSendersCard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Telegram setup: the whitelist turns away someone, and he adds his own id from what the app shows.
 * Only the newest rejected id was shown, nameless, so a stranger who kept messaging the bot during
 * setup could be added by mistake, and a lone whitelisted id becomes the owner's chat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramRejectedSendersTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() = RejectedSenderLog.clear()

    @After
    fun tearDown() = RejectedSenderLog.clear()

    private fun message(sender: Long, name: String?, username: String?) = TelegramIncomingMessage(
        updateId = sender,
        messageId = sender,
        chatId = sender,
        senderId = sender,
        text = "hi",
        senderName = name,
        senderUsername = username,
    )

    @Test
    fun `the last three senders turned away are kept, newest first, with their names`() = runBlocking {
        val service = Robolectric.buildService(TelegramBotService::class.java).create().get()
        val cfg = TelegramBotConfig(token = "t", enabled = true, whitelist = setOf(1L))
        service.handleIncoming(cfg, message(101, "Old Stranger", null))
        service.handleIncoming(cfg, message(102, "Robin", "robin_k"))
        service.handleIncoming(cfg, message(103, null, "spammer"))
        service.handleIncoming(cfg, message(104, "Night Bot", "night"))
        // The same sender again moves up instead of filling a second slot.
        service.handleIncoming(cfg, message(102, "Robin", "robin_k"))

        val recent = RejectedSenderLog.recent()
        assertEquals(listOf(102L, 104L, 103L), recent.map { it.senderId })
        assertEquals("Robin (@robin_k) · 102", recent[0].label())
        assertEquals("@spammer · 103", recent[2].label())
    }

    @Test
    fun `the sender's username is read from the update, cleaned`() {
        assertEquals("robin_k", telegramUsername(buildJsonObject { put("username", "robin_k") }))
        assertEquals("evil", telegramUsername(buildJsonObject { put("username", "ev\nil") }))
        assertNull(telegramUsername(buildJsonObject { put("first_name", "No Handle") }))
    }

    @Test
    fun `adding a turned-away sender asks first whether it is him`() {
        val added = mutableListOf<Long>()
        val senders = listOf(
            RejectedSender(102, 102, 0, name = "Robin", username = "robin_k"),
            RejectedSender(104, 104, 0, name = "Night Bot", username = "night"),
        )
        compose.setContent {
            MaterialTheme { RejectedSendersCard(rejected = senders, onConfirmAdd = { added += it.senderId }) }
        }
        compose.onNodeWithText("Night Bot (@night) · 104").assertExists()

        compose.onAllNodesWithText("Add")[1].performClick()
        compose.onNodeWithText("Is this you?").assertExists()
        assertTrue("nothing is added before he confirms", added.isEmpty())
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(added.isEmpty())

        compose.onAllNodesWithText("Add")[0].performClick()
        compose.onNodeWithText("Yes, add").performClick()
        assertEquals(listOf(102L), added)
    }
}

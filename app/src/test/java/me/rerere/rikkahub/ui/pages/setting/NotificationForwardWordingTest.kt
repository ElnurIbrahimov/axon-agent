package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import android.content.res.Configuration
import java.util.Locale
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Group X carry-over 3 (C3): the notification settings and the model's manual say forwards go to
 * his own chat with the bot, in every language; with the bot off the page says so instead of
 * asking for a Default chat he has already set.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationForwardWordingTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun text(tag: String, id: Int): String {
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return app.createConfigurationContext(config).getString(id)
    }

    @Test
    fun theWhitelistHelpNoLongerPointsAtTheDefaultChat() {
        mapOf(
            "en" to "default Telegram chat",
            "ar" to "الافتراضية",
            "ja" to "デフォルト",
            "ko-KR" to "기본",
            "ru" to "по умолчанию",
            "zh-TW" to "預設",
            "zh" to "默认",
        ).forEach { (tag, old) ->
            val help = text(tag, R.string.setting_page_notifications_whitelist_help)
            assertFalse("$tag: $help", help.contains(old))
        }
        assertTrue(text("en", R.string.setting_page_notifications_whitelist_help).contains("your own chat with the bot"))
    }

    @Test
    fun withTheBotOffThePageSaysSoInsteadOfAskingForADefaultChat() {
        assertEquals(
            R.string.setting_page_notifications_forward_bot_off,
            notificationForwardLineRes(TelegramBotConfig(enabled = false, defaultChatId = 7L, whitelist = setOf(7L))),
        )
        assertEquals(
            R.string.setting_page_notifications_default_chat_unset,
            notificationForwardLineRes(TelegramBotConfig(enabled = true, defaultChatId = -100_555L, whitelist = setOf(7L, 42L))),
        )
        assertEquals(
            R.string.setting_page_notifications_default_chat_set,
            notificationForwardLineRes(TelegramBotConfig(enabled = true, defaultChatId = 7L, whitelist = setOf(7L))),
        )
    }

    @Test
    fun theManualSaysWhereForwardsReallyGo() {
        val tools = app.assets.open("default-skills/agent-core/TOOLS.md").bufferedReader().readText()
        assertFalse(tools.contains("default Telegram chat"))
        assertTrue(tools.contains("forwards_to_own_telegram_chat"))
    }
}

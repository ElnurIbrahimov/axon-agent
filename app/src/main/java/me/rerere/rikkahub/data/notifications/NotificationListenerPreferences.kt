package me.rerere.rikkahub.data.notifications

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.notificationListenerDataStore by preferencesDataStore(name = "notification_listener")

/**
 * Mirrors TelegramBotPreferences. Two string keys under the hood, each a comma-separated list
 * of package names: the forward whitelist and the apps left out of the notification history.
 * Keep the storage shape simple - the consumers are the listener service, the history store
 * and the settings page.
 */
class NotificationListenerPreferences(private val context: Context) {
    private val store = context.notificationListenerDataStore

    private val K_WHITELIST = stringPreferencesKey("whitelist")
    private val K_HISTORY_LEFT_OUT = stringPreferencesKey("history_left_out")

    val flow = store.data.map { p ->
        NotificationListenerConfig(
            whitelist = parseWhitelist(p[K_WHITELIST].orEmpty()),
            historyLeftOut = parseWhitelist(p[K_HISTORY_LEFT_OUT].orEmpty()),
        )
    }

    suspend fun current(): NotificationListenerConfig = flow.first()

    suspend fun update(fn: (NotificationListenerConfig) -> NotificationListenerConfig) {
        store.edit { p ->
            val cur = NotificationListenerConfig(
                whitelist = parseWhitelist(p[K_WHITELIST].orEmpty()),
                historyLeftOut = parseWhitelist(p[K_HISTORY_LEFT_OUT].orEmpty()),
            )
            val next = fn(cur)
            p[K_WHITELIST] = next.whitelist.sorted().joinToString(",")
            p[K_HISTORY_LEFT_OUT] = next.historyLeftOut.sorted().joinToString(",")
        }
    }

    private fun parseWhitelist(s: String): Set<String> =
        s.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "com.android.systemui" && it != context.packageName }
            .toSet()
}

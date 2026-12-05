package me.rerere.rikkahub.data.intentions

import android.app.Notification
import androidx.core.app.NotificationCompat

/** What a posted notification says about who wrote, read live and never stored. */
data class MessageSignal(
    val packageName: String,
    /** The notification carries a MessagingStyle (any app that has one counts as a messenger). */
    val hasMessagingStyle: Boolean,
    val isGroup: Boolean,
    /** The name on the newest message; null when it has none. */
    val lastSender: String?,
    /** The newest message is his own (MessagingStyle gives it no person). */
    val lastFromSelf: Boolean,
    val title: String?,
    val conversationTitle: String?,
)

/**
 * Person cues (memory plan 2): "when Ilqar writes". Pure; the listener only hands over what the
 * notification says, and nothing of it is kept.
 */
object PersonCueMatcher {

    /** Messaging apps; any other app counts only when its notification has a MessagingStyle. */
    val MESSAGING_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.thunderdog.challegram",
        "org.thoughtcrime.securesms",
        "com.facebook.orca",
        "com.facebook.mlite",
        "com.instagram.android",
        "com.viber.voip",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.Slack",
        "com.discord",
        "com.microsoft.teams",
    )

    /**
     * Who wrote: the newest message's person; without a MessagingStyle, the title (or the
     * conversation title) of a one-to-one chat. In a group only the sender counts, never the group
     * title, so a group without a readable sender gives null. His own message gives null.
     */
    fun senderOf(signal: MessageSignal): String? {
        if (!signal.hasMessagingStyle && signal.packageName !in MESSAGING_PACKAGES) return null
        if (signal.hasMessagingStyle) {
            if (signal.lastFromSelf) return null
            signal.lastSender?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (signal.isGroup) return null
        return signal.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: signal.conversationTitle?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * True when [sender] is the cue's person or one of its aliases: every word of the name appears
     * as a whole word, in order, after folding ("İlqar" = "ilqar" = "Ilqar Həsənov"; "Ali" is not
     * "Alina"; Cyrillic folds the same way).
     */
    fun matches(spec: CueSpec, sender: String): Boolean {
        if (spec.type != CueTypes.PERSON) return false
        val words = CueText.tokens(sender)
        if (words.isEmpty()) return false
        return (listOfNotNull(spec.person) + spec.aliases).any { name ->
            CueText.containsPhrase(words, CueText.tokens(name))
        }
    }

    /** A cheap look at the style name, so most notifications are passed over without parsing. */
    fun mayBeMessage(packageName: String, notification: Notification): Boolean {
        if (packageName in MESSAGING_PACKAGES) return true
        // From API 24 the compat MessagingStyle builds the platform one, which names itself here.
        val extras = notification.extras ?: return false
        return extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().endsWith("MessagingStyle")
    }

    /** Reads [notification] into a [MessageSignal] (no copy of it is kept anywhere). */
    fun signalOf(packageName: String, notification: Notification): MessageSignal {
        val extras = notification.extras
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        val last = style?.messages?.lastOrNull()
        val isGroup = style?.isGroupConversation
            ?: (extras?.getBoolean(NotificationCompat.EXTRA_IS_GROUP_CONVERSATION) == true)
        return MessageSignal(
            packageName = packageName,
            hasMessagingStyle = style != null,
            isGroup = isGroup,
            lastSender = last?.person?.name?.toString(),
            lastFromSelf = last != null && last.person == null,
            title = extras?.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
            conversationTitle = extras?.getCharSequence(NotificationCompat.EXTRA_CONVERSATION_TITLE)?.toString(),
        )
    }
}

package me.rerere.rikkahub.data.intentions

import android.app.Application
import android.app.Notification
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 3.1 - "when Ilqar writes": who wrote, matched as whole folded words. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonCueMatcherTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun person(name: String, vararg aliases: String) =
        CueSpec(type = CueTypes.PERSON, person = name, aliases = aliases.toList())

    private fun signal(
        pkg: String = "com.whatsapp",
        style: Boolean = true,
        group: Boolean = false,
        sender: String? = null,
        self: Boolean = false,
        title: String? = null,
        conversationTitle: String? = null,
    ) = MessageSignal(pkg, style, group, sender, self, title, conversationTitle)

    @Test
    fun `dotted capital I and plain i are the same name`() {
        assertTrue(PersonCueMatcher.matches(person("İlqar"), "ilqar"))
        assertTrue(PersonCueMatcher.matches(person("ilqar"), "İlqar Həsənov"))
        assertTrue(PersonCueMatcher.matches(person("Şəbnəm"), "Sebnem 🌸"))
    }

    @Test
    fun `whole words only`() {
        assertFalse(PersonCueMatcher.matches(person("Ali"), "Alina"))
        assertTrue(PersonCueMatcher.matches(person("Ali"), "Ali Həsənov"))
        assertFalse(PersonCueMatcher.matches(person("Ali"), "Alibek"))
        assertFalse(PersonCueMatcher.matches(person("Ali"), "Vali"))
    }

    @Test
    fun `Cyrillic folds the same way`() {
        assertTrue(PersonCueMatcher.matches(person("Алина"), "алина"))
        assertFalse(PersonCueMatcher.matches(person("Али"), "Алина"))
        assertTrue(PersonCueMatcher.matches(person("Алёна"), "Алена Петрова"))
    }

    @Test
    fun `aliases count`() {
        val spec = person("Rauf", "Rafo", "R. Əliyev")
        assertTrue(PersonCueMatcher.matches(spec, "Rafo"))
        assertTrue(PersonCueMatcher.matches(spec, "R. Eliyev"))
        assertFalse(PersonCueMatcher.matches(spec, "Rafael"))
        assertFalse(PersonCueMatcher.matches(spec.copy(type = CueTypes.APP), "Rauf"))
    }

    @Test
    fun `in a group the sender counts, not the group title`() {
        val group = signal(group = true, sender = "Rauf", conversationTitle = "İlqar's birthday", title = "İlqar's birthday")
        assertEquals("Rauf", PersonCueMatcher.senderOf(group))
        assertFalse(PersonCueMatcher.matches(person("İlqar"), PersonCueMatcher.senderOf(group)!!))
        // A group whose sender cannot be read is skipped rather than matched on its title.
        assertNull(PersonCueMatcher.senderOf(signal(style = false, group = true, title = "İlqar's birthday")))
        // His own message in the chat is not a message from anyone.
        assertNull(PersonCueMatcher.senderOf(signal(sender = null, self = true, title = "İlqar")))
    }

    @Test
    fun `non-messaging apps are ignored unless they use MessagingStyle`() {
        assertNull(PersonCueMatcher.senderOf(signal(pkg = "com.google.android.gm", style = false, title = "İlqar")))
        assertEquals("İlqar", PersonCueMatcher.senderOf(signal(pkg = "com.example.chat", style = true, sender = "İlqar")))
        // A messenger without the style falls back to the title of a one-to-one chat.
        assertEquals("İlqar", PersonCueMatcher.senderOf(signal(pkg = "org.telegram.messenger", style = false, title = "İlqar")))
    }

    @Test
    fun `reads the newest sender from a real group notification`() {
        val me = Person.Builder().setName("Me").build()
        val style = NotificationCompat.MessagingStyle(me)
            .setConversationTitle("Family")
            .setGroupConversation(true)
            .addMessage("first", 1L, Person.Builder().setName("İlqar").build())
            .addMessage("second", 2L, Person.Builder().setName("Rauf").build())
        val notification: Notification = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Family")
            .setStyle(style)
            .build()
        // Any app's MessagingStyle notification is looked at, not only the listed messengers.
        assertTrue(PersonCueMatcher.mayBeMessage("com.example.chat", notification))
        val signal = PersonCueMatcher.signalOf("com.whatsapp", notification)
        assertTrue(signal.hasMessagingStyle)
        assertTrue(signal.isGroup)
        assertEquals("Rauf", PersonCueMatcher.senderOf(signal))
        assertFalse(PersonCueMatcher.matches(person("İlqar"), PersonCueMatcher.senderOf(signal)!!))
    }

    @Test
    fun `a plain notification from a mail app gives no sender`() {
        val notification = NotificationCompat.Builder(context, "test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("İlqar")
            .setContentText("Re: dataset")
            .build()
        assertFalse(PersonCueMatcher.mayBeMessage("com.google.android.gm", notification))
        val signal = PersonCueMatcher.signalOf("com.google.android.gm", notification)
        assertFalse(signal.hasMessagingStyle)
        assertNull(PersonCueMatcher.senderOf(signal))
    }
}

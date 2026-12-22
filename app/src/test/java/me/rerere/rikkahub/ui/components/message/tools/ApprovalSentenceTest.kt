package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** U2 - an approval asks in one plain sentence: the verb, what it acts on, and whether it can be taken back. */
class ApprovalSentenceTest {

    private fun ask(tool: String, json: String, target: ApprovalTarget? = null) =
        approvalSentence(tool, Json.parseToJsonElement(json), target)

    @Test
    fun `a screen tap names the button and the app it lands on`() {
        val s = ask("tap", """{"x":540,"y":1820}""", ApprovalTarget("Search", "Chrome"))
        assertEquals("Tap “Search” in Chrome", s.text)
        assertFalse(s.irreversible)
        assertEquals("Tap the point 540, 1820", ask("tap", """{"x":540,"y":1820}""").text)
        assertEquals("Tap a point 50% across and 90% down", ask("tap", """{"nx":500,"ny":900}""").text)
    }

    @Test
    fun `a press on a web page names the button and the site`() {
        val s = ask("browser_click", """{"selector":"#buy"}""", ApprovalTarget("Place your order", "shop.example"))
        assertEquals("Press “Place your order” in shop.example", s.text)
        assertTrue(s.irreversible)
        assertEquals("selector: #buy", ask("browser_click", """{"selector":"#buy"}""").keyArgs)
    }

    @Test
    fun `an overwrite says replace and the trash`() {
        assertEquals(
            "Replace /sdcard/Documents/notes.txt (the old file goes to the trash)",
            ask("write_text_file", """{"path":"/sdcard/Documents/notes.txt","content":"x","overwrite":true}""").text,
        )
        assertEquals(
            "Add to /sdcard/Documents/notes.txt",
            ask("write_text_file", """{"path":"/sdcard/Documents/notes.txt","content":"x","append":true,"overwrite":true}""").text,
        )
        assertEquals("Write /sdcard/Documents/notes.txt", ask("write_text_file", """{"path":"/sdcard/Documents/notes.txt","content":"x"}""").text)
    }

    @Test
    fun `sending and deleting say they can't be undone`() {
        val sms = ask("send_sms", """{"recipient":"+994501112233","body":"On my way,\n  see you"}""")
        assertEquals("Send an SMS to +994501112233: “On my way, see you”", sms.text)
        assertTrue(sms.irreversible)
        assertTrue(ask("delete_job", """{"id":"7"}""").irreversible)
        assertTrue(ask("mcp__github__delete_issue", """{"number":3}""").irreversible)
        assertTrue("a tap on Send", ask("tap", """{"x":1,"y":2}""", ApprovalTarget("Send", "WhatsApp")).irreversible)
        assertFalse(ask("launch_app", """{"package_name":"com.android.chrome"}""").irreversible)
    }

    @Test
    fun `a tool without its own wording reads its name and three plain arguments, secrets masked`() {
        val s = ask(
            "mcp__github__create_issue",
            """{"repo":"me/app","title":"Crash on start","api_key":"sk-live-123456","labels":["bug"],"body":"x"}""",
        )
        assertEquals("Create issue", s.text)
        val args = s.keyArgs.orEmpty()
        assertTrue(args, args.startsWith("repo: me/app · title: Crash on start"))
        assertFalse(args, args.contains("sk-live-123456"))
        assertEquals(3, args.split(" · ").size)
        assertNull(ask("tap", """{"x":1,"y":2}""").keyArgs)
    }

    @Test
    fun `a Telegram send names another chat and is not complete`() {
        val other = ask("telegram_send_message", """{"text":"hi","chat_id":123456}""")
        assertEquals("Send a Telegram message to chat 123456: “hi”", other.text)
        assertFalse("a chat the card cannot vouch for opens the chat", other.complete)
        val own = ask("telegram_send_message", """{"text":"hi"}""")
        assertEquals("Send a Telegram message: “hi”", own.text)
        assertTrue(own.complete)
    }

    @Test
    fun `a Telegram send to his own chat reads plainly, another chat says it is not his`() {
        fun send(json: String) = approvalSentence("telegram_send_message", Json.parseToJsonElement(json), ownTelegramChat = "555")
        val own = send("""{"text":"hi","chat_id":555}""")
        assertEquals("Send a Telegram message: “hi”", own.text)
        assertTrue(own.complete)
        val other = send("""{"text":"hi","chat_id":123456}""")
        assertEquals("Send a Telegram message to chat 123456 (not your chat): “hi”", other.text)
        assertFalse(other.complete)
    }

    @Test
    fun `a notification reply names the app`() {
        val key = "0|com.whatsapp|1|null|10123"
        assertEquals(
            "Reply “On my way” to a notification from com.whatsapp",
            ask("notification_reply", """{"notification_key":"$key","text":"On my way"}""").text,
        )
        assertEquals(
            "Reply “On my way” to a notification from WhatsApp",
            ask("notification_reply", """{"notification_key":"$key","text":"On my way"}""", ApprovalTarget(null, "WhatsApp")).text,
        )
        assertTrue(ask("notification_reply", """{"notification_key":"$key","text":"x"}""").irreversible)
        assertEquals(
            "the receipt speaks of it done",
            "Replied “x” to a notification from com.whatsapp",
            me.rerere.rikkahub.ui.components.message.pastTense(
                ask("notification_reply", """{"notification_key":"$key","text":"x"}""").text,
            ),
        )
        assertEquals(
            "Press “Mark as read” on a notification from com.whatsapp",
            ask("notification_action_click", """{"notification_key":"$key","action_title":"Mark as read"}""").text,
        )
        assertEquals(
            "Press button 1 on a notification from com.whatsapp",
            ask("notification_action_click", """{"notification_key":"$key","action_index":0}""").text,
        )
        assertEquals("Press a button on a notification", ask("notification_action_click", """{"notification_key":"k"}""").text)
        assertEquals("com.whatsapp", notificationPackage(key))
        assertNull(notificationPackage("0|nodots|1"))
        assertNull(notificationPackage(null))
    }

    @Test
    fun `long text is cut and a swipe says its way`() {
        val typed = ask("set_text", """{"text":"${"a".repeat(200)}"}""").text
        assertTrue(typed, typed.length < 100 && typed.endsWith("…”"))
        assertEquals("Swipe up", ask("swipe", """{"start_x":500,"start_y":1500,"end_x":510,"end_y":300}""").text)
    }
}

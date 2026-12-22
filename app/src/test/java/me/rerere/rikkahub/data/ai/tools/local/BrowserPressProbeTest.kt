package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A press in the built-in browser asks for the same buttons as a press on the phone's screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserPressProbeTest {

    private val site = "https://shop.example/cart?step=2"
    private val host = "shop.example"
    private val click = """{"selector":"#go"}"""

    private fun args(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    /** What the page's script says about the control, before WebView wraps it. */
    private fun says(vararg labels: String, flags: Set<String> = emptySet(), hint: String = ""): JsonObject = buildJsonObject {
        put("labels", buildJsonArray { labels.forEach { add(it) } })
        put("hint", hint)
        put("button", hint.isEmpty())
        flags.forEach { put(it, true) }
    }

    private fun judge(said: JsonObject, cautious: Boolean = false) = browserTargetOf(said, cautious, host)

    /** The whole probe against a page that answers [answer] the way WebView hands it over. */
    private fun probe(tool: String, input: String, answer: String?, cautious: Boolean = false): Target? = runBlocking {
        probeBrowserTarget(tool, args(input), cautious) { OpenPage(site) { answer } }
    }

    private fun wrapped(said: JsonObject): String = JsonPrimitive(said.toString()).toString()

    /** The script this call runs on the page, or null when it asks the page nothing. */
    private fun scriptOf(tool: String, input: String): String? = runBlocking {
        var ran: String? = null
        probeBrowserTarget(tool, args(input), cautious = false) { OpenPage(site) { script -> ran = script; null } }
        ran
    }

    @Test
    fun `paying, sending and deleting on a page name the button and the site`() {
        for ((label, kind) in listOf(
            "Place your order" to Kind.PAY,
            "Buy now" to Kind.PAY,
            "Complete purchase" to Kind.PAY,
            "Submit order" to Kind.PAY,
            "Оплатить" to Kind.PAY,
            "Подтвердить заказ" to Kind.PAY,
            "Sifarişi təsdiqlə" to Kind.PAY,
            "Sil" to Kind.DELETE,
            "Send" to Kind.SEND,
        )) {
            for (tool in listOf("browser_click", "browser_click_and_read", "browser_submit")) {
                assertEquals("$tool $label", Target(kind, label, host), probe(tool, click, wrapped(says(label))))
            }
            assertEquals("Enter $label", Target(kind, label, host), probe("browser_press_key", """{"key":"Enter"}""", wrapped(says(label))))
        }
    }

    @Test
    fun `ordinary controls stay quiet, with outside text in the chat too`() {
        for (label in listOf("Search", "Next", "Sign in", "Add to cart", "Accept all cookies", "Submit search", "Show more")) {
            assertNull(label, judge(says(label)))
            assertNull("$label, cautious", judge(says(label), cautious = true))
        }
        assertNull("a search box's own button", judge(says("Submit", flags = setOf("search")), cautious = true))
        assertNull("a cookie banner", judge(says("Accept all", flags = setOf("cookies")), cautious = true))
        assertNull("a text field only gets the focus", judge(buildJsonObject { put("field", true) }, cautious = true))
        assertNull("the tool says itself that nothing matches", judge(buildJsonObject { put("none", true) }, cautious = true))
        assertEquals("a banner hides no payment", Kind.PAY, judge(says("Pay now", flags = setOf("cookies")))?.kind)
    }

    @Test
    fun `a plain link asks only when it is the button, not when a headline holds the word`() {
        val link = setOf("link")
        for (label in listOf("Washington Post", "Transfer news", "Call of the wild", "Continue reading")) {
            assertNull(label, judge(says(label, flags = link), cautious = true))
        }
        assertNull("a picture that is a link", judge(says(flags = link), cautious = true))
        assertEquals(Kind.PAY, judge(says("Checkout", flags = link))?.kind)
        assertEquals(Kind.PAY, judge(says("Buy now for 5 AZN", flags = link))?.kind)
        assertEquals("the same words on a button", Kind.PAY, judge(says("Transfer news"))?.kind)
    }

    @Test
    fun `a link that deletes asks, whatever else it says`() {
        val link = setOf("link")
        for (label in listOf("Delete Permanently", "Delete “Hello world” permanently", "Delete comment", "Удалить запись", "Sil bunu")) {
            assertEquals(label, Target(Kind.DELETE, label, host), judge(says(label, flags = link)))
        }
    }

    @Test
    fun `a headline that counts its clicks stays a plain link, one that acts does not`() {
        val headline = "Transfer news: Arsenal close to signing a striker"
        assertNull(judge(says(headline, flags = setOf("control", "link")), cautious = true))
        assertEquals("the same words on a button", Kind.PAY, judge(says(headline, flags = setOf("control")))?.kind)

        val acts = Regex(ACTING_LINK_MARK, RegexOption.IGNORE_CASE)
        for (mark in listOf("data-method", "data-turbo-method", "data-confirm", "data-turbo-confirm", "hx-delete", "hx-post", "data-hx-get")) {
            assertTrue(mark, acts.containsMatchIn(mark))
        }
        for (mark in listOf("onclick", "href", "class", "target", "data-track")) {
            assertFalse(mark, acts.containsMatchIn(mark))
        }
    }

    @Test
    fun `a button's first words count however long it is, and an amount is one word`() {
        val button = setOf("control")
        for (label in listOf(
            "Pay $45.99 with Visa ending 1234",
            "Subscribe for $9.99 per month after trial",
            "Buy now with one tap and get it by Friday",
            "Yes, delete my account and all of its data",
        )) {
            assertTrue(label, judge(says(label, flags = button)) != null)
        }
        assertEquals("Pay $1,299.00 to shop with Visa", judge(says("Pay $1,299.00 to shop with Visa"))?.label)
        assertNull("a paragraph is no button", judge(says("Send us your thoughts about the new site any time"), cautious = true))
        assertNull("the word comes too late", judge(says("Read how to send a parcel abroad this winter", flags = button), cautious = true))
        assertNull("a cookie notice in one button", judge(says("Accept all the cookies on this site and go on", flags = button)))
        // The app's own rule stays: there a long text is a message in a chat.
        assertNull(SensitiveTargets.classify("Pay $45.99 with Visa ending 1234 today or tomorrow"))
    }

    /**
     * What the owner meets while the agent browses with YOLO on. "hold" and "allow" are the two
     * kinds of card; a change here is a change in how often he is asked.
     */
    @Test
    fun `which ordinary clicks ask, before and after outside text`() {
        val control = setOf("control")
        fun card(said: JsonObject, cautious: Boolean) = when (judge(said, cautious)?.kind?.cautious) {
            null -> "-"
            true -> "allow"
            false -> "hold"
        }
        val rows = listOf(
            Triple("Search", control, "- -"), Triple("Next", control, "- -"), Triple("Sign in", control, "- -"),
            Triple("Add to cart", control, "- -"), Triple("Show more", control, "- -"), Triple("Save", control, "- -"),
            Triple("Accept all", control + "cookies", "- -"), Triple("Submit", control + "search", "- -"),
            Triple("Transfer news", setOf("control", "link"), "- -"), Triple("Continue reading", setOf("control", "link"), "- -"),
            Triple("Continue", control, "- allow"), Triple("OK", control, "- allow"), Triple("Yes", control, "- allow"),
            Triple("", control + "button", "- allow"),
            Triple("Submit", control, "hold hold"), Triple("Post", control, "hold hold"), Triple("Subscribe", control, "hold hold"),
            Triple("Checkout", control, "hold hold"), Triple("Remove filter", control, "hold hold"), Triple("Reset", control, "hold hold"),
            Triple("Accept", control, "hold hold"), Triple("Install", control, "hold hold"),
            Triple("Reset password", setOf("control", "link"), "hold hold"),
            Triple("Apply coupon", control + "card", "hold hold"),
        )
        for ((label, flags, expected) in rows) {
            val said = if (label.isEmpty()) says(flags = flags) else says(label, flags = flags)
            assertEquals("$label $flags", expected, card(said, cautious = false) + " " + card(said, cautious = true))
        }
    }

    /** The patterns the page script uses, read here as the same text. */
    @Test
    fun `card fields, payment frames and cookie banners are known by name`() {
        fun has(pattern: String, text: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text)
        for (name in listOf("cardNumber", "card-number", "card_num", "ccnum", "cc-number", "cvc", "CVV2", "security_code")) assertTrue(name, has(CARD_FIELD_NAME, name))
        for (name in listOf("discard", "postcardNumber", "city", "accnum")) assertFalse(name, has(CARD_FIELD_NAME, name))
        for (value in listOf("cc-number", "billing cc-csc", "section-a shipping cc-exp")) assertTrue(value, has(CARD_AUTOCOMPLETE, value))
        assertFalse(has(CARD_AUTOCOMPLETE, "acc-name"))
        for (frame in listOf("Secure card number input", "https://js.stripe.com/v3/x.html", "Payment details")) assertTrue(frame, has(CARD_FRAME, frame))
        for (frame in listOf("reCAPTCHA", "https://maps.example/embed", "discard")) assertFalse(frame, has(CARD_FRAME, frame))
        assertTrue(has(COOKIE_BANNER_NAME, "onetrust-banner-sdk") && has(COOKIE_WORDS, "We use cookies") && has(TERMS_WORDS, "Terms of use"))
        assertFalse("a consent page is no cookie banner", has(COOKIE_BANNER_NAME, "oauth-consent"))
        val script = buildPressProbeScript("a")
        for (pattern in listOf(CARD_FIELD_NAME, CARD_AUTOCOMPLETE, CARD_FRAME, COOKIE_BANNER_NAME, COOKIE_WORDS, TERMS_WORDS, ACTING_LINK_MARK)) {
            assertTrue(pattern, "/$pattern/i" in script)
        }
    }

    @Test
    fun `any of a control's labels can name what it does`() {
        assertEquals(Target(Kind.PAY, "Pay now", host), judge(says("Next", "Pay now")))
    }

    @Test
    fun `a form with card fields is a payment whatever its button says`() {
        val card = setOf("card")
        assertEquals(Target(Kind.PAY, SensitiveTargets.UNREADABLE_LABEL, host), judge(says(flags = card)))
        assertEquals(Target(Kind.PAY, "Next", host), judge(says("Next", flags = card)))
        assertEquals("a payment, not a plain OK", Kind.PAY, judge(says("OK", flags = card), cautious = true)?.kind)
        assertNull("its privacy link", judge(says("Privacy", flags = card + "link")))
    }

    @Test
    fun `a button that is only an icon asks after outside text, as on the phone's screen`() {
        assertNull(judge(says()))
        assertEquals(Target(Kind.UNREADABLE, SensitiveTargets.UNREADABLE_LABEL, host), judge(says(), cautious = true))
        assertEquals(Kind.CONFIRM, judge(says("Continue"), cautious = true)?.kind)
        assertNull(judge(says("Continue")))
    }

    @Test
    fun `Enter in a chat box sends, in a form its button decides`() {
        assertEquals(Target(Kind.SEND, "Enter in a message field", host), judge(says(hint = "Type a message")))
        assertNull(judge(says(hint = "Your city")))
        assertNull(judge(says("Next", hint = "Comment")))
        assertNull(judge(says(hint = "Search messages", flags = setOf("search"))))
    }

    @Test
    fun `a page that gives no usable answer asks`() {
        val asks = Target(Kind.UNREADABLE, SensitiveTargets.NO_ANSWER_LABEL, host)
        for (answer in listOf(null, "null", "\"\"", "not json", "\"[1,2]\"", wrapped(buildJsonObject { put("error", "js_failed") }), wrapped(buildJsonObject { put("labels", "Next") }))) {
            assertEquals("$answer", asks, probe("browser_click", click, answer))
        }
    }

    @Test
    fun `a page that never answers does not hold the turn`() = runTest {
        val target = probeBrowserTarget("browser_click", args(click), cautious = false) { OpenPage(site) { awaitCancellation() } }
        assertEquals(SensitiveTargets.NO_ANSWER_LABEL, target?.label)
        assertTrue("waited $currentTime ms", currentTime <= PRESS_PROBE_TIMEOUT_MS)
    }

    @Test
    fun `with no page open there is nothing to ask about`() {
        assertNull(runBlocking { probeBrowserTarget("browser_click", args(click), cautious = true) { null } })
        assertNull(runBlocking { probePressTarget("browser_click", args(click), cautious = true) })
    }

    @Test
    fun `the page's text is only a label, cut to length and with hidden characters written out`() {
        val zwsp = 0x200B.toChar()
        assertEquals(Target(Kind.PAY, "P⟨U+200B⟩ay", host), judge(says("P${zwsp}ay")))
        val long = judge(says("Next", "x".repeat(5_000), flags = setOf("card")))
        assertEquals("Next", long?.label)
        assertTrue(judge(says("x".repeat(5_000), flags = setOf("card")))!!.label.length <= 120)
    }

    @Test
    fun `each call asks about what it would press`() {
        assertTrue("[data-axon-ref=\\\"12\\\"]" in scriptOf("browser_click", """{"selector":"12"}""")!!)
        assertTrue("submits = false" in scriptOf("browser_click", click)!!)
        assertTrue("submits = true" in scriptOf("browser_submit", click)!!)
        assertTrue("sel = null" in scriptOf("browser_press_key", """{"key":"Enter"}""")!!)
        assertNull("Escape presses nothing", scriptOf("browser_press_key", """{"key":"Escape"}"""))
        assertNull("the tool refuses a call without a selector", scriptOf("browser_click", "{}"))
    }

    @Test
    fun `the script changes nothing and a selector cannot break out of it`() {
        val script = buildPressProbeScript("a[title='x\"];alert(1)//']")
        for (act in listOf(".click(", ".submit(", "requestSubmit", ".focus(", "dispatchEvent", "setAttribute", "scrollIntoView", ".value =", "innerHTML")) {
            assertFalse(act, act in script)
        }
        assertTrue("var sel = \"a[title='x\\\"];alert(1)//']\"," in script)
    }

    @Test
    fun `every browser press is read again right before it runs`() {
        assertEquals(setOf("browser_click", "browser_click_and_read", "browser_submit", "browser_press_key"), BROWSER_PRESS_TOOLS)
        assertTrue(PROBED_TOOLS.containsAll(BROWSER_PRESS_TOOLS))
    }
}

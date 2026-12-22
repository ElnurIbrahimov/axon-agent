package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * F8 - a screen action whose target commits something the owner cannot take back: sending,
 * paying, deleting, accepting terms, granting a permission. Such a tap asks every time, past
 * YOLO and past a chat grant, and the card names the button. Labels are matched in English,
 * Azerbaijani and Russian (the app's languages), as whole words so "Sil" is not "Silver".
 *
 * While outside text from anywhere but his phone's own screen is in the chat and not cleared
 * ([cautiousFor]), a press also asks on a wider list (OK, Confirm, Yes, Continue, ...: [Kind.CONFIRM])
 * and on a control with no words and no id at all ([Kind.UNREADABLE]); those cards take a plain Allow.
 */
object SensitiveTargets {

    /** [cautious]: a kind only the wider check finds; its card asks with a plain Allow, not a hold. */
    enum class Kind(val wire: String, val cautious: Boolean = false) {
        SEND("send"), PAY("pay"), DELETE("delete"), ACCEPT("accept"), GRANT("grant"), CALL("call"),
        CONFIRM("confirm", cautious = true), UNREADABLE("unreadable", cautious = true),
    }

    /**
     * What the action would press: [label] as read from the screen, in [packageName]. On a page in
     * the built-in browser that is the site's host.
     */
    data class Target(val kind: Kind, val label: String, val packageName: String?) {
        fun toJson(): JsonObject = buildJsonObject {
            put("kind", kind.wire)
            put("label", label)
            packageName?.let { put("package", it) }
        }
    }

    const val METADATA_KEY = "sensitive_target"

    /** The target the owner approved, from the tool's metadata. */
    fun of(tool: UIMessagePart.Tool): Target? {
        val json = tool.metadata?.get(METADATA_KEY) as? JsonObject ?: return null
        val kind = (json["kind"] as? JsonPrimitive)?.contentOrNull?.let { wire -> Kind.entries.firstOrNull { it.wire == wire } }
            ?: return null
        val label = (json["label"] as? JsonPrimitive)?.contentOrNull ?: return null
        return Target(kind, label, (json["package"] as? JsonPrimitive)?.contentOrNull)
    }

    private val PHRASES: Map<Kind, List<String>> = mapOf(
        // First: "Submit order" and "Send money" pay, though they also hold a word that sends.
        Kind.PAY to listOf(
            "pay", "pay now", "buy", "buy now", "purchase", "checkout", "check out", "place order", "order now",
            "confirm payment", "confirm order", "subscribe", "donate", "transfer", "send money",
            "place your order", "complete order", "complete your order", "complete purchase", "submit order",
            "ödə", "ödəyin", "ödəniş et", "satın al", "sifariş et", "sifariş ver", "abunə ol", "köçür",
            "sifarişi təsdiqlə",
            "оплатить", "оплата", "купить", "оформить заказ", "заказать", "подписаться", "перевести",
            "подтвердить заказ", "завершить заказ",
        ),
        Kind.SEND to listOf(
            "send", "send now", "send message", "post", "publish", "submit", "tweet",
            "göndər", "göndərin", "göndərmək", "dərc et",
            "отправить", "отправь", "послать", "опубликовать",
        ),
        Kind.DELETE to listOf(
            "delete", "remove", "erase", "uninstall", "wipe", "clear all", "clear data", "reset", "factory reset",
            "delete account", "delete for everyone",
            // Samsung Gallery, My Files and Notes delete by moving to the Recycle bin.
            "move to recycle bin", "move to trash", "move to bin",
            "sil", "silin", "silmək", "hamısını sil", "sıfırla", "zibil qutusuna",
            "удалить", "удали", "стереть", "очистить", "сбросить", "переместить в корзину",
        ),
        Kind.ACCEPT to listOf(
            "accept", "i accept", "agree", "i agree", "accept and continue", "agree and continue",
            "qəbul et", "qəbul edirəm", "razıyam",
            "принять", "принимаю", "согласен", "согласиться",
        ),
        Kind.GRANT to listOf(
            "allow", "grant", "permit", "allow all the time", "while using the app", "only this time", "install",
            // T5: making an app the default SMS app or assistant hands it his messages or his screen.
            "set as default", "use as default", "make default",
            "icazə ver", "icazə verin", "quraşdır", "defolt olaraq təyin et", "defolt et",
            "разрешить", "установить", "сделать по умолчанию", "использовать по умолчанию",
        ),
        // Placing a call (voice or video) costs money and reaches a person at once.
        Kind.CALL to listOf(
            "call", "call back",
            "zəng", "zəng et", "zəng edin", "videozəng",
            "позвонить", "звонок", "вызов", "видеовызов", "видеозвонок",
        ),
    )

    /** The wider list: a go-ahead that is harmless alone but can finish what outside text set up. */
    private val CONFIRM_PHRASES: List<String> = listOf(
        "ok", "okay", "confirm", "yes", "continue", "proceed", "approve", "authorize", "authorise",
        "təsdiq", "təsdiqlə", "təsdiqləyin", "bəli", "davam", "tamam",
        "ок", "хорошо", "подтвердить", "подтверждаю", "да", "продолжить", "одобрить", "утвердить", "авторизовать",
    )

    /** T5: Save in Settings (Private DNS, a VPN profile, a network), in the app's three languages. */
    private val SETTINGS_SAVE: List<String> = listOf("save", "yadda saxla", "saxla", "сохранить")

    /** The label of a press on a control with no text, no description, no labelled child and no id. */
    const val UNREADABLE_LABEL = "a control with no label"

    /** The label of a press on a web page that gave no usable answer about it. */
    const val NO_ANSWER_LABEL = "a control the page did not name"

    // "İ".lowercase() is "i" plus a combining dot (U+0307): dropped, so "İcazə ver" reads as "icazə ver".
    private fun words(text: String): List<String> =
        text.lowercase().replace("\u0307", "").split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun List<String>.holds(phrase: String): Boolean {
        val p = words(phrase)
        return p.isNotEmpty() && windowed(p.size).any { it == p }
    }

    /**
     * [holds]; on a plain [link] a one-word phrase must be the whole label: "Checkout", not
     * "Washington Post". Words that delete are no headline words, so they always count.
     */
    private fun List<String>.names(phrase: String, link: Boolean): Boolean =
        holds(phrase) && (!link || size == 1 || words(phrase).size > 1)

    /**
     * The kind of commitment a button label names, or null. A label is checked as words: a
     * phrase must appear as consecutive whole words. Cookie banners ("Accept all cookies") are
     * not a commitment worth a prompt on every page.
     */
    fun classify(label: String?): Kind? = classify(label, cautious = false)

    /**
     * [classify], plus with [cautious] the wider list ([Kind.CONFIRM]) on labels of up to four words.
     * T5: in Settings ([packageName]) a Save commits a network setting (Private DNS, a VPN profile).
     * [link]: a web page's plain link, whose words are often a headline ("Transfer news"); a word
     * that deletes counts there too ("Delete Permanently").
     */
    fun classify(label: String?, cautious: Boolean, packageName: String? = null, link: Boolean = false): Kind? {
        val tokens = words(label ?: return null)
        if (tokens.isEmpty()) return null
        if ("cookies" in tokens || "cookie" in tokens) return null
        if (tokens.size <= MAX_LABEL_WORDS) {
            for ((kind, phrases) in PHRASES) {
                if (phrases.any { tokens.names(it, link && kind != Kind.DELETE) }) return kind
            }
            if (packageName in ScreenTargetGuard.SETTINGS_PACKAGES && SETTINGS_SAVE.any { tokens.holds(it) }) return Kind.GRANT
        }
        if (cautious && tokens.size <= MAX_CONFIRM_WORDS && CONFIRM_PHRASES.any { tokens.names(it, link) }) return Kind.CONFIRM
        return null
    }

    /**
     * Whether a press is judged with the wider list: outside text from anywhere but his phone's own
     * screen is in this chat and not cleared ([ShellRisk.untrustedSourceInChat] leaving the screen
     * out; the screen is what the press acts on). A call the owner approved as one of the wider kinds
     * ([approved]) stays judged that way at resume, at run time and in the tool, so his "I trust this
     * chat" while its card waits cannot turn that approved press into a refusal.
     */
    fun cautiousFor(approved: Target?, messages: List<UIMessage>): Boolean =
        approved?.kind?.cautious == true || ShellRisk.untrustedSourceInChat(messages, skipOwnScreen = true) != null

    /** Longer text than a button's is a paragraph that happens to contain "send", not a button. */
    private const val MAX_LABEL_WORDS = 6

    /** "Yes, it's me" is four words; a longer line holding "ok" is a sentence, not the button. */
    private const val MAX_CONFIRM_WORDS = 4
}

package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart

/**
 * F8 - a screen action whose target commits something the owner cannot take back: sending,
 * paying, deleting, accepting terms, granting a permission. Such a tap asks every time, past
 * YOLO and past a chat grant, and the card names the button. Labels are matched in English,
 * Azerbaijani and Russian (the app's languages), as whole words so "Sil" is not "Silver".
 */
object SensitiveTargets {

    enum class Kind(val wire: String) { SEND("send"), PAY("pay"), DELETE("delete"), ACCEPT("accept"), GRANT("grant"), CALL("call") }

    /** What the action would press: [label] as read from the screen, in [packageName]. */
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
        Kind.SEND to listOf(
            "send", "send now", "send message", "post", "publish", "submit", "tweet",
            "göndər", "göndərin", "göndərmək", "dərc et",
            "отправить", "отправь", "послать", "опубликовать",
        ),
        Kind.PAY to listOf(
            "pay", "pay now", "buy", "buy now", "purchase", "checkout", "check out", "place order", "order now",
            "confirm payment", "confirm order", "subscribe", "donate", "transfer", "send money",
            "ödə", "ödəyin", "ödəniş et", "satın al", "sifariş et", "sifariş ver", "abunə ol", "köçür",
            "оплатить", "оплата", "купить", "оформить заказ", "заказать", "подписаться", "перевести",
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
            "icazə ver", "icazə verin", "quraşdır",
            "разрешить", "установить",
        ),
        // Placing a call (voice or video) costs money and reaches a person at once.
        Kind.CALL to listOf(
            "call", "call back",
            "zəng", "zəng et", "zəng edin", "videozəng",
            "позвонить", "звонок", "вызов", "видеовызов", "видеозвонок",
        ),
    )

    // "İ".lowercase() is "i" plus a combining dot (U+0307): dropped, so "İcazə ver" reads as "icazə ver".
    private fun words(text: String): List<String> =
        text.lowercase().replace("\u0307", "").split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }

    /**
     * The kind of commitment a button label names, or null. A label is checked as words: a
     * phrase must appear as consecutive whole words. Cookie banners ("Accept all cookies") are
     * not a commitment worth a prompt on every page.
     */
    fun classify(label: String?): Kind? {
        val tokens = words(label ?: return null)
        if (tokens.isEmpty() || tokens.size > MAX_LABEL_WORDS) return null
        if ("cookies" in tokens || "cookie" in tokens) return null
        for ((kind, phrases) in PHRASES) {
            for (phrase in phrases) {
                val p = words(phrase)
                if (p.isNotEmpty() && tokens.windowed(p.size).any { it == p }) return kind
            }
        }
        return null
    }

    /** Longer text than a button's is a paragraph that happens to contain "send", not a button. */
    private const val MAX_LABEL_WORDS = 6
}

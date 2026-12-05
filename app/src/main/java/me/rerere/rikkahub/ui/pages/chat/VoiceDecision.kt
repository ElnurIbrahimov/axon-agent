package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults

/** A spoken answer to a pending tool approval. */
internal enum class VoiceDecision { APPROVE, DENY, UNCLEAR }

private val VOICE_NEGATION = Regex(
    """\b(no|nope|not|never|don't|dont|do not|cancel|stop|reject|deny|denied|wait|hold on)\b|[不别否]|取消|拒绝|停""",
)

/** Azerbaijani and Russian negations, matched as whole words (the `\b` above is ASCII-only on the JVM). */
private val VOICE_NEGATION_WORDS = setOf(
    "yox", "xeyr", "olmaz", "etmə", "dayan", "dur", "gözlə", "ləğv", "imtina", "rədd",
    "нет", "не", "нельзя", "отмена", "отмени", "отменить", "стоп", "стой", "подожди", "отклонить", "отказ",
)

private val VOICE_APPROVALS = setOf(
    "yes", "yeah", "yep", "ok", "okay", "approve", "approved", "allow", "confirm", "go ahead",
    "do it", "yes please", "是", "好", "好的", "可以", "允许", "同意", "批准", "行",
    "hə", "bəli", "olar", "hə olar", "bəli olar", "yaxşı", "oldu", "razıyam", "təsdiq", "təsdiqlə",
    "icazə ver", "icazə verirəm", "davam et", "et", "elə",
    "да", "давай", "да давай", "ок", "окей", "хорошо", "можно", "да можно", "конечно", "да конечно",
    "разрешаю", "подтверждаю", "согласен", "согласна", "делай",
)

/**
 * A negation anywhere wins ("no, don't do it" holds "do it", 不可以 holds 可以); only an
 * utterance that is exactly a short yes approves; anything else is unclear and asked again.
 */
internal fun parseVoiceDecision(utterance: String): VoiceDecision {
    val normalized = utterance.lowercase()
        .replace('’', '\'')
        // "İ".lowercase() leaves a combining dot that would split "İcazə" in two.
        .replace(Char(0x0307).toString(), "")
        .replace(Regex("""[^\p{L}\p{N}\s']"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    return when {
        normalized.isEmpty() -> VoiceDecision.UNCLEAR
        VOICE_NEGATION.containsMatchIn(normalized) -> VoiceDecision.DENY
        normalized.split(' ').any { it in VOICE_NEGATION_WORDS } -> VoiceDecision.DENY
        normalized in VOICE_APPROVALS -> VoiceDecision.APPROVE
        else -> VoiceDecision.UNCLEAR
    }
}

/**
 * Tools that could not run unattended (shell, SMS, screen control, deletes) take a tap on the
 * phone, never a spoken yes - the same line the web companion draws for a remote approval.
 */
internal fun voiceApprovalNeedsTap(toolName: String): Boolean = !ToolApprovalDefaults.allowedUnattended(toolName)

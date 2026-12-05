package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Voice approvals matched "approve" words anywhere and checked them first, so "no, don't do it"
 * (contains "do it"), "that's not ok", "don't allow it", 不可以 and 不同意 all APPROVED the
 * pending tool. A negation now always wins and only a plain short yes approves.
 */
class VoiceDecisionTest {

    @Test
    fun `negations deny even when they contain a yes word`() {
        listOf(
            "No, don't do it",
            "that's not ok",
            "don't allow it",
            "Nope.",
            "cancel that",
            "wait",
            "不可以",
            "不同意",
            "不好",
            "取消",
        ).forEach { assertEquals(it, VoiceDecision.DENY, parseVoiceDecision(it)) }
    }

    @Test
    fun `a plain short yes approves`() {
        listOf("yes", "Yes!", "OK.", "okay", "approve", "go ahead", "do it", "可以", "好的", "同意")
            .forEach { assertEquals(it, VoiceDecision.APPROVE, parseVoiceDecision(it)) }
    }

    @Test
    fun `azerbaijani and russian answers are understood`() {
        listOf("Bəli", "hə", "Olar.", "İcazə ver", "да", "Давай!", "хорошо")
            .forEach { assertEquals(it, VoiceDecision.APPROVE, parseVoiceDecision(it)) }
        listOf("Yox", "xeyr", "olmaz", "yox, etmə", "нет", "Нет, не надо", "отмена", "не отправляй")
            .forEach { assertEquals(it, VoiceDecision.DENY, parseVoiceDecision(it)) }
    }

    @Test
    fun `anything else asks again`() {
        listOf("yes but check the folder first", "is it ok to send", "", "hmm", "what does it do")
            .forEach { assertEquals(it, VoiceDecision.UNCLEAR, parseVoiceDecision(it)) }
    }

    @Test
    fun `risky tools need a tap even after a spoken yes`() {
        assertTrue(voiceApprovalNeedsTap("termux_run_command"))
        assertTrue(voiceApprovalNeedsTap("send_sms"))
        assertTrue(voiceApprovalNeedsTap("delete_file"))
        assertFalse(voiceApprovalNeedsTap("search_web"))
    }
}

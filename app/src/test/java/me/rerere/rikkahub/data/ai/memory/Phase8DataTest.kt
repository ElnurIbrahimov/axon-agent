package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.commitments.sameCommitment
import me.rerere.rikkahub.service.AppOrigin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Commitments in any language, lasting memories, and the owner's own chats. */
class Phase8DataTest {

    @Test
    fun `commitments in other scripts are compared by their words`() {
        assertTrue(sameCommitment("Anama zəng etmək cümə günü", "anama zəng etmək cümə günü!"))
        assertFalse("two promises sharing only a number are not one", sameCommitment("Позвонить маме 5", "Купить хлеб 5"))
        assertTrue(sameCommitment("Позвонить маме в пятницу", "позвонить маме в пятницу."))
    }

    @Test
    fun `people and preferences never fade into the archive`() {
        assertTrue("person" in ARCHIVE_EXEMPT_KINDS)
        assertTrue("preference" in ARCHIVE_EXEMPT_KINDS)
        assertFalse("event" in ARCHIVE_EXEMPT_KINDS)
    }

    @Test
    fun `machine-made chats are recognised by title`() {
        assertTrue(AppOrigin.isMachineChatTitle("[Scheduled] Morning brief"))
        assertTrue(AppOrigin.isMachineChatTitle("[Sub-agent] research"))
        assertTrue(AppOrigin.isMachineChatTitle("[External] hello"))
        assertFalse(AppOrigin.isMachineChatTitle("[Telegram 123]"))
        assertFalse(AppOrigin.isMachineChatTitle("Trip to Baku"))
    }

    @Test
    fun `the Azerbaijani capital and dotless i match their lowercase forms`() {
        assertTrue(sameCommitment("İclasa hazırlaşmaq", "iclasa hazırlaşmaq"))
        assertTrue(sameCommitment("Işığı söndürmək", "ışığı söndürmək"))
    }
}

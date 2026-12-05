package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.ai.isStandingMemory
import me.rerere.rikkahub.data.db.entity.MEMORY_REVISION_REASONS
import me.rerere.rikkahub.service.chat.profileExcludes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F11/F13 - which rows are applied as standing, which feed the profile, which reasons a revision keeps. */
class MemoryHygieneTest {

    @Test
    fun `the profile leaves out archived rows and nightly insights`() {
        assertTrue(profileExcludes("archived,food"))
        assertTrue(profileExcludes("$INSIGHT_TAG,family"))
        assertFalse(profileExcludes("kind:fact,family"))
        assertFalse(profileExcludes(null))
    }

    @Test
    fun `review and insight edits keep their own reason`() {
        assertTrue("review" in MEMORY_REVISION_REASONS)
        assertTrue("insight" in MEMORY_REVISION_REASONS)
    }

    @Test
    fun `preferences, routines and key rows are standing`() {
        assertTrue(isStandingMemory("kind:preference,formatting"))
        assertTrue(isStandingMemory("kind:procedure"))
        assertTrue(isStandingMemory("kind:fact,importance:high,allergy"))
        assertFalse(isStandingMemory("kind:fact,family"))
        assertFalse(isStandingMemory(null))
    }
}

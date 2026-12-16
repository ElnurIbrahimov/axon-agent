package me.rerere.rikkahub.web

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W6 - removing a fresh draft attachment in the browser asked for a phone tap, like deleting any
 * file. A browser's own upload from this server run, under a day old and used by no message, now
 * goes without one; every other delete still needs the phone.
 */
class WebUploadOwnersTest {

    private val now = 1_800_000_000_000L
    private val hour = 60L * 60 * 1000

    private fun decide(
        owner: String? = "s-me",
        caller: String? = "s-me",
        createdAt: Long = now - hour,
        referenced: Boolean = false,
    ): Boolean = runBlocking {
        draftUploadDeletableWithoutPhone(owner, caller, createdAt, now) { referenced }
    }

    @Test
    fun `your own fresh unused upload goes without the phone`() {
        assertTrue(decide())
        assertTrue(decide(createdAt = now))
        assertTrue(decide(createdAt = now - FRESH_DRAFT_UPLOAD_MILLIS + 1))
    }

    @Test
    fun `another browser's upload needs the phone`() {
        assertFalse(decide(caller = "s-other"))
        assertFalse(decide(caller = null))
    }

    @Test
    fun `an upload nobody owns in this run needs the phone`() {
        assertFalse(decide(owner = null, caller = null))
        assertFalse(decide(owner = null))
    }

    @Test
    fun `an upload a day old or more needs the phone`() {
        assertFalse(decide(createdAt = now - FRESH_DRAFT_UPLOAD_MILLIS))
        assertFalse(decide(createdAt = now - 3 * FRESH_DRAFT_UPLOAD_MILLIS))
        // A clock that moved backwards is not "fresh" either.
        assertFalse(decide(createdAt = now + hour))
    }

    @Test
    fun `an upload something uses needs the phone`() {
        assertFalse(decide(referenced = true))
    }

    @Test
    fun `an in-use scan that fails asks the phone`() = runBlocking {
        val decided = draftUploadDeletableWithoutPhone("s-me", "s-me", now - hour, now) {
            error("settings not readable")
        }
        assertFalse(decided)
    }

    @Test
    fun `the message scan runs only when the cheap checks pass`() = runBlocking {
        var scans = 0
        draftUploadDeletableWithoutPhone("s-me", "s-other", now - hour, now) { scans++; false }
        draftUploadDeletableWithoutPhone("s-me", "s-me", now - 2 * FRESH_DRAFT_UPLOAD_MILLIS, now) { scans++; false }
        assertEquals(0, scans)
        draftUploadDeletableWithoutPhone("s-me", "s-me", now - hour, now) { scans++; false }
        assertEquals(1, scans)
    }

    @Test
    fun `the owners table records, forgets and keeps only the newest entries`() {
        val owners = WebUploadOwners(maxEntries = 2)
        owners.record(1, "s-a")
        owners.record(2, "s-b")
        assertEquals("s-a", owners.ownerOf(1))
        owners.forget(1)
        assertNull(owners.ownerOf(1))
        owners.record(3, "s-c")
        owners.record(4, "s-d")
        assertNull("the oldest entry made room", owners.ownerOf(2))
        assertEquals("s-c", owners.ownerOf(3))
        assertEquals("s-d", owners.ownerOf(4))
    }
}

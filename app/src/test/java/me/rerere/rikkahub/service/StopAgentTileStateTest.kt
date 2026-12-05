package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Stop tile is lit while a chat turn or a workflow run is working, not chat turns alone. */
class StopAgentTileStateTest {

    @Test
    fun `a running workflow lights the tile with no chat working`() {
        assertTrue(stopTileBusy(chats = 0, runs = listOf("success", "running")))
    }

    @Test
    fun `a working chat lights the tile`() {
        assertTrue(stopTileBusy(chats = 1, runs = emptyList()))
    }

    @Test
    fun `finished runs and no chat leave it idle`() {
        assertFalse(stopTileBusy(chats = 0, runs = listOf("success", "aborted", "failed", "cancelled")))
        assertFalse(stopTileBusy(chats = 0, runs = emptyList()))
    }
}

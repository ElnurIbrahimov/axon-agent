package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupManifestTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `roundtrip keeps conversations and flags`() {
        val manifest = BackupManifest(
            createdAtEpochMs = 123L,
            appVersion = "2.6.0-myagent",
            includesDatabase = true,
            includesFiles = false,
            includesCredentials = false,
            conversationCount = 1,
            assistantCount = 3,
            conversations = listOf(
                BackupConversationRef(
                    id = "c1", title = "Hello", assistantId = "a1", updateAt = 456L, messageCount = 9,
                ),
            ),
        )
        val decoded = decodeBackupManifest(json, json.encodeToString(manifest).toByteArray())!!
        assertEquals(manifest, decoded)
        assertEquals(1, decoded.conversations.size)
        assertTrue(decoded.includesDatabase)
    }

    @Test
    fun `garbage bytes decode to null`() {
        assertNull(decodeBackupManifest(json, "{not json".toByteArray()))
        assertNull(decodeBackupManifest(json, byteArrayOf()))
    }

    @Test
    fun `unknown fields are tolerated for forward compatibility`() {
        val decoded = decodeBackupManifest(
            json,
            """{"formatVersion":99,"createdAtEpochMs":1,"futureField":true}""".toByteArray(),
        )!!
        assertEquals(1L, decoded.createdAtEpochMs)
        assertEquals(0, decoded.conversationCount)
    }
}

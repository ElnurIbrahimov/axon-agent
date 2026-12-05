package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A restored portable-credential snapshot that decrypts but cannot be decoded (damaged, or from an
 * incompatible version) threw out of the apply step, which keeps its files "so the next launch
 * retries": the same failure on every launch, forever, and the other snapshot never applied. A
 * snapshot that can never apply is dropped like an undecryptable one.
 */
class PortableSnapshotDecodeTest {

    @Test
    fun `a snapshot that cannot be decoded is dropped, not retried forever`() {
        val dir = Files.createTempDirectory("portable").toFile()
        try {
            val file = File(dir, "telegram_bot.json").apply { writeText("{ this is not a snapshot") }
            val snapshot = PortableCredentials.decodeSnapshot(file) {
                Json.decodeFromString(PortableCredentials.TelegramSnapshot.serializer(), it.decodeToString())
            }
            assertNull(snapshot)
            assertFalse(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}

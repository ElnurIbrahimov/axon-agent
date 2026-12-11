package me.rerere.rikkahub.ui.pages.setting.storage

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The on-device models, llama.cpp's and LiteRT's, with llama.cpp's saved prompt starts, are their own line on the
 *  Storage page and count in the total. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalModelsStorageTest {

    @Test
    fun `both runtimes' model folders are counted as local models`() {
        val app = RuntimeEnvironment.getApplication()
        val models = File(app.filesDir, "local-models").apply { deleteRecursively() }
        File(models, "llamacpp").mkdirs()
        File(models, "litert").mkdirs()
        File(models, "llamacpp/spark.gguf").writeBytes(ByteArray(3_000))
        File(models, "litert/gemma.litertlm").writeBytes(ByteArray(2_000))

        val stats = computeStorageStats(app)
        assertEquals(5_000L, stats.localModelsBytes)
        assertEquals(
            stats.databaseBytes + stats.mediaBytes + stats.filesBytes + stats.workspaceBytes + 5_000L,
            stats.usedBytes,
        )
        models.deleteRecursively()
    }

    @Test
    fun `llama cpp's saved prompt starts count with the local models`() {
        val app = RuntimeEnvironment.getApplication()
        val models = File(app.filesDir, "local-models").apply { deleteRecursively() }
        File(models, "llamacpp").mkdirs()
        File(models, "llamacpp/spark.gguf").writeBytes(ByteArray(3_000))
        val starts = File(app.filesDir, "llama-prompt-starts").apply { deleteRecursively(); mkdirs() }
        File(starts, "a1.state").writeBytes(ByteArray(1_500))

        assertEquals(4_500L, computeStorageStats(app).localModelsBytes)
        models.deleteRecursively()
        starts.deleteRecursively()
    }
}

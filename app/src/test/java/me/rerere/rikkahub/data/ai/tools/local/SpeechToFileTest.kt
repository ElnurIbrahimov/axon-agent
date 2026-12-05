package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.ui.pages.imggen.isImageRow
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.provider.TTSProviderSetting
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Fix round 1, untested spots: text_to_speech's save_to_file inside the tool, with a stand-in
 * speech engine (the file is written, read back VERIFIED, refused with no engine), and a
 * generated song's gallery path (it shows in the Music row, not the image grid).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechToFileTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var files: FilesManager

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        files = FilesManager(context, FilesRepository(db.managedFileDao()), scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun `the engine's speech is saved as a wav file and returned as audio`() = runBlocking {
        val pcm = ByteArray(480) { 7 }
        val parts = speechToChatFile("Hello there", TTSProviderSetting.OpenAI(), { _, request ->
            assertEquals("Hello there", request.text)
            flowOf(AudioChunk(pcm, AudioFormat.PCM, sampleRate = 24_000, isLast = true))
        }, files)

        val audio = parts.filterIsInstance<UIMessagePart.Audio>().single()
        val saved = File(android.net.Uri.parse(audio.url).path!!)
        assertTrue(saved.isFile)
        assertEquals("RIFF", String(saved.readBytes(), 0, 4))
        assertEquals(44L + pcm.size, saved.length())
        val result = parts.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(result, result.contains("\"effect\":\"verified\"") && result.contains("audio/wav"))
    }

    @Test
    fun `with no speech engine chosen it says so`() = runBlocking {
        val parts = speechToChatFile("Hello", null, { _, _ -> error("never called") }, files)
        val text = parts.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(text, text.contains("no_speech_engine"))
    }

    @Test
    fun `a generated song is a gallery row of the music section`() {
        assertEquals("upload/music_1.mp3", musicGalleryPath("/data/user/0/me.rerere.rikkahub/files/upload/music_1.mp3"))
        assertFalse(
            "not in the image grid",
            isImageRow(GenMediaEntity(path = "upload/music_1.mp3", modelId = "m", prompt = "p", createAt = 0, type = GenMediaEntity.TYPE_MUSIC_GENERATION)),
        )
    }
}

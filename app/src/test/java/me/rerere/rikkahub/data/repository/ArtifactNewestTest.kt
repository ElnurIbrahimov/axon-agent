package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** U5 - a shortcut pinned on any version opens the newest one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArtifactNewestTest {

    @Test
    fun `any version leads to the newest`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repository = ArtifactRepository(db.artifactDao())
            val first = repository.save(kind = "html", content = "<html><title>Piano</title>1</html>", source = "chat", nowMs = 1L)
            val second = repository.save(kind = "html", content = "<html><title>Piano</title>2</html>", source = "chat", nowMs = 2L)
            assertEquals(2, second.version)
            assertEquals(second.id, repository.newestOf(first.id)?.id)
            assertEquals(second.id, repository.newestOf(second.id)?.id)
            assertNull(repository.newestOf("gone"))
        } finally {
            db.close()
        }
    }
}

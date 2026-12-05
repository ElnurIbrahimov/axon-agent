package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The manifest's conversation index (what the backup browser lists) was read from the LIVE
 * database after the archive's copy was taken, so a chat created or deleted in between made it
 * disagree with the archive. It is now read from the copy itself; this covers the query.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ManifestConversationIndexTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun conversation(id: String, nodes: Int, ephemeral: Boolean = false) {
        db.conversationDao().insert(
            ConversationEntity(
                id = id, assistantId = "a1", title = "title $id", nodes = "[]", createAt = 1, updateAt = 5,
                chatSuggestions = "[]", isPinned = false, isEphemeral = ephemeral,
            ),
        )
        db.messageNodeDao().insertAll(
            (0 until nodes).map { MessageNodeEntity(id = "$id-$it", conversationId = id, nodeIndex = it, messages = "[]", selectIndex = 0) },
        )
    }

    @Test
    fun `the index lists the database's conversations with their message counts`() = runBlocking {
        conversation("c1", nodes = 2)
        conversation("c2", nodes = 1, ephemeral = true)

        val refs = DatabaseBackup.manifestConversationRefs(db.openHelper.readableDatabase)

        assertEquals(listOf(BackupConversationRef(id = "c1", title = "title c1", assistantId = "a1", updateAt = 5, messageCount = 2)), refs)
    }
}

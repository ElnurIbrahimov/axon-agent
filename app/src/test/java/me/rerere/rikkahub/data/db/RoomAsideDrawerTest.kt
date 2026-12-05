package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.room.RoomConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** C3 - an aside is opened from its line in its room; the drawer's Rooms section lists rooms only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomAsideDrawerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `the drawer's rooms leave asides out`() = runBlocking {
        val dao = db.conversationDao()
        val room = Uuid.random()
        dao.insert(room("trip", RoomConfig.encode(RoomConfig(purpose = "plan the trip"))))
        dao.insert(room("old", "{}"))
        dao.insert(room("aside", RoomConfig.encode(RoomConfig(purpose = "talking it through", asideOf = room, asideFrom = Uuid.random()))))

        assertEquals(setOf("trip", "old"), dao.observeRooms().first().map { it.id }.toSet())
    }

    private fun room(id: String, config: String) = ConversationEntity(
        id = id,
        assistantId = "a1",
        title = id,
        nodes = "[]",
        createAt = 1_000L,
        updateAt = 1_000L,
        chatSuggestions = "[]",
        isPinned = false,
        participants = "[]",
        roomMode = "mention",
        roomConfig = config,
    )
}

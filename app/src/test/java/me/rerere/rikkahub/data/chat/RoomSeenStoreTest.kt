package me.rerere.rikkahub.data.chat

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** C4 - where he left each room: the seen mark, and his last few messages typed there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomSeenStoreTest {

    private val store get() = RoomSeenStore(RuntimeEnvironment.getApplication())

    @Test
    fun `a room has no mark until it is seen, and the mark never goes back`() {
        val room = Uuid.random()
        assertNull(store.mark(room))
        store.advance(room, null)
        assertEquals(0L, store.mark(room))
        store.advance(room, 50L)
        store.advance(room, 20L)
        assertEquals(50L, store.mark(room))
        assertNull(store.mark(Uuid.random()))
    }

    @Test
    fun `his typed messages keep their order, the newest eight, and a re-added one moves last`() {
        val room = Uuid.random()
        val ids = List(10) { Uuid.random() }
        ids.forEach { store.typed(room, it) }
        // Each read makes a new store over the same "room_seen" preferences: the list is kept there,
        // not in the store object.
        assertEquals(ids.takeLast(8), store.typedHere(room).toList())

        // Typed again, an old one comes back last and the oldest kept goes.
        store.typed(room, ids[0])
        assertEquals(ids.subList(3, 10) + ids[0], store.typedHere(room).toList())
        // One already kept moves last without growing the list.
        store.typed(room, ids[5])
        assertEquals(ids.subList(3, 5) + ids.subList(6, 10) + ids[0] + ids[5], store.typedHere(room).toList())
        assertEquals(8, store.typedHere(room).size)

        // Each room keeps its own.
        assertEquals(emptySet<Uuid>(), store.typedHere(Uuid.random()))
    }
}

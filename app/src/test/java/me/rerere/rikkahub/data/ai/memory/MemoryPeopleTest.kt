package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.pages.entities.sameNameAs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** M4 - a name that may be two people is flagged, kept out of recall hops and summaries, and split only by the owner. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryPeopleTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = "a1"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `two relationships on one name make it ambiguous until the owner says otherwise`() {
        assertEquals(setOf("colleague", "cousin"), entityRoles(listOf("My colleague Kamran sent the figures", "Cousin Kamran visits in December")))
        assertEquals(setOf("sibling"), entityRoles(listOf("Şəbnəm is my sister", "Şəbnəm lives in Ganja")))
        assertEquals(setOf("colleague", "friend"), entityRoles(listOf("Kamran - həmkar", "Kamran - мой друг")))
        assertTrue(entityAmbiguous("entity", listOf("colleague Kamran", "cousin Kamran")))
        assertFalse(entityAmbiguous(ONE_PERSON_TYPE, listOf("colleague Kamran", "cousin Kamran")))
        assertEquals(ONE_PERSON_NO_INSIGHT_TYPE, asOnePerson(NO_INSIGHT_ENTITY_TYPE))
        assertEquals(ONE_PERSON_NO_INSIGHT_TYPE, withNoInsight(ONE_PERSON_TYPE))
        assertEquals("kamran#3" to "Kamran (3)", splitName("kamran", "Kamran", setOf("kamran", "kamran#2")))
        assertEquals("kamran#2" to "Kamran (2)", splitName("kamran#2", "Kamran (2)", setOf("kamran")))
    }

    @Test
    fun `the owner's split moves the picked memories to a second person, and a merge brings them back`() = runBlocking {
        val work = repo.addMemory(scope, "User's colleague Kamran sent the final figures").id
        val visit = repo.addMemory(scope, "User's cousin Kamran is visiting in December").id
        val dinner = repo.addMemory(scope, "Cousin Kamran likes plov").id
        listOf(work, visit, dinner).forEach { repo.attachEntities(it, scope, listOf("Kamran")) }
        val kamran = repo.entitiesOfAssistant(scope).single()
        assertTrue(entityAmbiguous(kamran.type, repo.memoriesForEntity(kamran.id).map { it.content }))
        assertTrue("an ambiguous name gets no nightly summary", repo.insightGroups(scope).none { it.entityId == kamran.id })

        val second = repo.splitEntity(kamran, listOf(visit, dinner))
        assertNotNull(second)
        assertEquals("Kamran (2)", second!!.name)
        assertEquals("kamran#2", second.normalizedName)
        assertEquals(listOf(work), repo.memoriesForEntity(kamran.id).map { it.id })
        assertEquals(setOf(visit, dinner), repo.memoriesForEntity(second.id).map { it.id }.toSet())
        val after = repo.entitiesOfAssistant(scope)
        assertTrue(after.all { !entityAmbiguous(it.type, repo.memoriesForEntity(it.id).map { m -> m.content }) })
        assertEquals(listOf(second.id), sameNameAs(after.first { it.id == kamran.id }, after).map { it.id })

        repo.mergeEntities(keep = after.first { it.id == kamran.id }, remove = second)
        assertEquals(setOf(work, visit, dinner), repo.memoriesForEntity(kamran.id).map { it.id }.toSet())
        assertEquals(1, repo.entitiesOfAssistant(scope).size)
    }

    @Test
    fun `a split that would move nothing or everything is refused`() = runBlocking {
        val a = repo.addMemory(scope, "colleague Kamran").id
        val b = repo.addMemory(scope, "cousin Kamran").id
        listOf(a, b).forEach { repo.attachEntities(it, scope, listOf("Kamran")) }
        val kamran = repo.entitiesOfAssistant(scope).single()
        assertEquals(null, repo.splitEntity(kamran, emptyList()))
        assertEquals(null, repo.splitEntity(kamran, listOf(a, b)))
        repo.confirmSamePerson(kamran)
        assertFalse(entityAmbiguous(repo.entitiesOfAssistant(scope).single().type, listOf("colleague Kamran", "cousin Kamran")))
    }
}

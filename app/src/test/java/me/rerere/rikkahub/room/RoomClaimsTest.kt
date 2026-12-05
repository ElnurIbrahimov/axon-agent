package me.rerere.rikkahub.room

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** C3 - the claims list: its rules are SQL predicates, so a real in-memory Room runs them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomClaimsTest {

    private lateinit var db: AppDatabase
    private lateinit var claims: RoomClaimStore
    private var now = 1_000L
    private var nextId = 0
    private val room = "room-1"
    private val ana = "assistant-ana"
    private val ben = "assistant-ben"
    private val names = mapOf(ana to "Ana", ben to "Ben")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        claims = RoomClaimStore(db.roomClaimDao(), nowMs = { now++ }, newId = { "c${++nextId}aaaa-0000" })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun status(id: String) = runBlocking { claims.read(room).single { it.id == id }.status }

    @Test
    fun `a claim is backed and disputed by others, never by its author`() = runBlocking {
        val id = claims.add(room, ana, "The API allows 100 calls a minute", "api docs page", decision = false)!!
        assertEquals(RoomClaimEntity.Status.STATED.wire, status(id))

        assertFalse("its author cannot back it", claims.back(room, id, ana))
        assertTrue(claims.back(room, id, ben))
        assertFalse("nor back it twice", claims.back(room, id, ben))
        assertEquals(RoomClaimEntity.Status.BACKED.wire, status(id))

        assertFalse("its author cannot dispute it", claims.dispute(room, id, ana, "no"))
        assertTrue(claims.dispute(room, id, ben, "it is 60 since v2"))
        val row = claims.read(room).single()
        assertEquals(RoomClaimEntity.Status.DISPUTED.wire, row.status)
        assertEquals(ben, row.disputedBy)
        assertEquals("it is 60 since v2", row.dispute)

        assertFalse("only its author withdraws it", claims.withdraw(room, id, ben))
        assertTrue(claims.withdraw(room, id, ana))
        assertFalse("not twice", claims.back(room, id, ben))
        assertFalse("another room's id does nothing", claims.withdraw("room-2", id, null))
    }

    @Test
    fun `a decision is recorded as decided and cannot be backed or disputed, the owner may remove anything`() = runBlocking {
        val id = claims.add(room, ana, "Use Postgres for the store", null, decision = true)!!
        assertEquals(RoomClaimEntity.Status.DECIDED.wire, status(id))
        assertFalse(claims.back(room, id, ben))
        assertFalse(claims.dispute(room, id, ben, "MySQL is fine"))
        assertTrue("the owner takes it off", claims.withdraw(room, id, member = null))
        assertNull("a blank claim is not recorded", claims.add(room, ana, "   ", null, decision = false))
    }

    @Test
    fun `the cue shows decisions, then disputes, with author, source and the dispute`() = runBlocking {
        val stated = claims.add(room, ben, "Caching halves the cost", null, decision = false)!!
        val disputed = claims.add(room, ana, "The API allows 100 calls a minute", "api docs", decision = false)!!
        claims.dispute(room, disputed, ben, "it is 60 since v2")
        claims.add(room, ben, "Ship the cache first", null, decision = true)
        val gone = claims.add(room, ana, "Old idea", null, decision = false)!!
        claims.withdraw(room, gone, ana)

        val cue = RoomClaims.renderForCue(claims.read(room), names)
        val lines = cue.lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0], lines[0].startsWith("- [decided] Ship the cache first (Ben)"))
        assertTrue(lines[1], lines[1].startsWith("- [disputed] The API allows 100 calls a minute (Ana; source: api docs; Ben disputes: it is 60 since v2)"))
        assertTrue(lines[2], lines[2].contains("[stated] Caching halves the cost") && lines[2].endsWith("claim_id=" + RoomTaskFlow.shortId(stated)))
        assertEquals("", RoomClaims.renderForCue(emptyList(), names))
        val text = RoomPreamble.cue(RoomCue(WakeReason.HOST, ownerName = "Sam", leadName = "Ana", claims = cue))
        assertTrue(text, text.contains("Claims and decisions so far:\n- [decided] Ship the cache first"))
    }

    @Test
    fun `members work the list through room_claims, and room_board shows it`() = runBlocking {
        fun tools(member: String) = createRoomTools(
            store = RoomTaskStore(db.roomTaskDao()),
            invocation = ToolInvocationContext(callerAssistantId = member, callerConversationId = room),
            memberNames = names,
            claims = claims,
        )
        suspend fun call(member: String, tool: String, args: String) = Json.parseToJsonElement(
            tools(member).first { it.name == tool }.execute(Json.parseToJsonElement(args).jsonObject)
                .joinToString("") { (it as? UIMessagePart.Text)?.text.orEmpty() },
        ).jsonObject

        val stated = call(ana, "room_claims", """{"action":"state","text":"The API allows 100 calls a minute","source":"api docs"}""")
        assertEquals("true", stated["ok"]?.jsonPrimitive?.content)
        val shortId = stated["claim_id"]!!.jsonPrimitive.content
        val own = call(ana, "room_claims", """{"action":"back","claim_id":"$shortId"}""")
        assertTrue(own.toString(), own["error"]!!.jsonPrimitive.content.startsWith("not_backable"))
        val noReason = call(ben, "room_claims", """{"action":"dispute","claim_id":"$shortId"}""")
        assertTrue(noReason["error"]!!.jsonPrimitive.content.startsWith("reason_required"))
        val disputed = call(ben, "room_claims", """{"action":"dispute","claim_id":"$shortId","reason":"60 since v2"}""")
        assertEquals("disputed", disputed["action"]!!.jsonPrimitive.content)

        val board = call(ben, "room_board", "{}")
        assertTrue(board.toString(), board["claims"]!!.jsonPrimitive.content.contains("Ben disputes: 60 since v2"))
        assertTrue("room_claims is listed with the room tools", "room_claims" in ROOM_TOOL_NAMES)
    }
}

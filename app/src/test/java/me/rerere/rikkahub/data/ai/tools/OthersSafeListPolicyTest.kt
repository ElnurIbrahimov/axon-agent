package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Group E fix round 4 (the owner's decision, 2026-12-03): someone other than him gets only
 * [OTHERS_SAFE_TOOLS]. Every member must be a read that touches nothing of his: a READ_ONLY tool,
 * or a web read reviewed here; never a spend, a write, device control or anything privileged, a
 * read of his personal data or a call only he may make. Adding a tool to the list means adding it
 * to [reviewed] below, with the reason.
 */
class OthersSafeListPolicyTest {

    /** Each member and why it is safe for someone else's chat. */
    private val reviewed: Map<String, String> = mapOf(
        "search_web" to "a web search (his search provider, no data of his in it)",
        "web_fetch" to "a public page: GET or HEAD only, public hosts only, no saved keys there",
        "web_extract" to "a public page's readable text, as web_fetch",
        "get_weather" to "the weather for a city named in the call",
        TOOL_SEARCH_NAME to "finds tools in the turn's own list, which is the safe list",
        "render_chart" to "a chart on screen from numbers in the call; saving it is refused there",
        "get_time_info" to "the date, the time and the time zone",
        UPDATE_PLAN_TOOL_NAME to "the turn's own task list",
        "room_pass" to "a room member staying quiet, or one emoji on a message in the room; it reads and changes nothing",
    )

    /** Web reads that leave the phone, reviewed one by one: nothing of his goes out with them. */
    private val reviewedRemoteReads = setOf("search_web", "web_fetch", "web_extract", "get_weather")

    @Test
    fun theListIsTheReviewedOne() {
        assertEquals(reviewed.keys, OTHERS_SAFE_TOOLS)
    }

    @Test
    fun everyMemberIsAReadThatTouchesNothingOfHis() {
        val deviceControl = TOOL_FAMILIES.getValue("device control")
        OTHERS_SAFE_TOOLS.forEach { name ->
            val policy = TOOL_POLICY_CLASSES[name]
            assertNotNull("$name is a registered, classified tool", policy)
            assertTrue(
                "$name is $policy: only READ_ONLY, or a reviewed web read",
                policy == ToolPolicyClass.READ_ONLY || (policy == ToolPolicyClass.REMOTE_READ && name in reviewedRemoteReads),
            )
            assertFalse("$name reads his personal data", name in PERSONAL_READ_TOOLS)
            assertFalse("$name is his alone", name in PRESENCE_ONLY)
            assertFalse("$name controls his phone", name in deviceControl)
            assertFalse("$name is a side effect exempted from asking", name in INTERACTIVE_AUTO_APPROVE)
            assertFalse("$name reads his data with no arguments", requiresPresence(name, "{}"))
        }
    }

    @Test
    fun aRoomMemberMayStayQuietInSomeoneElsesTurn() {
        // A room bridged to someone else's chat: its members are offered room_pass and its call runs there.
        val offered = othersSafeTools(listOf(me.rerere.rikkahub.room.roomPassTool()))
        assertEquals(listOf("room_pass"), offered.map { it.name })
        assertFalse(othersCallRefused("room_pass", "{}"))
        assertFalse(othersCallRefused("room_pass", """{"react":"😂"}"""))
    }

    @Test
    fun spendingWritingAndPrivilegedClassesAreNeverOnIt() {
        val forbidden = setOf(ToolPolicyClass.SPEND, ToolPolicyClass.WRITE_LOCAL, ToolPolicyClass.WRITE_REMOTE, ToolPolicyClass.PRIVILEGED)
        val offenders = OTHERS_SAFE_TOOLS.filter { TOOL_POLICY_CLASSES[it] in forbidden }
        assertTrue("on the safe list but spends, writes or is privileged: $offenders", offenders.isEmpty())
    }
}

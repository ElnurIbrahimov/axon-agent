package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.provider.AlarmClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TOOL_FAMILIES
import me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.ToolPolicyClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Calendar
import kotlin.uuid.Uuid

/**
 * T1: set_alarm and set_timer set a real alarm or timer in his clock app through Android's
 * alarm-clock intents, with no clock screen (EXTRA_SKIP_UI), and only in a turn he is present for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AlarmIntentTest {

    private val app get() = RuntimeEnvironment.getApplication()

    /** His in-app chat: present. */
    private val inApp = ToolInvocationContext(callerConversationId = Uuid.random().toString())

    private fun clockApp() {
        val pm = shadowOf(app.packageManager)
        val clock = ComponentName("com.example.clock", "com.example.clock.SetAlarm")
        pm.addActivityIfNotPresent(clock)
        for (action in listOf(AlarmClock.ACTION_SET_ALARM, AlarmClock.ACTION_SET_TIMER)) {
            pm.addIntentFilterForActivity(clock, IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) })
        }
    }

    private fun call(tool: me.rerere.ai.core.Tool, args: String): JsonObject = runBlocking {
        val text = tool.execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().single().text
        Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    /** Axon on screen (or not) and what the phone's next alarm reads back as. */
    private fun gate(mayOpen: Boolean = true, next: () -> Long? = { null }) = object : ClockGate {
        override fun mayOpen() = mayOpen
        override fun nextAlarm() = next()
    }

    private val open = gate()

    @After
    fun forgetHisChat() {
        ownerChat?.let { me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.unmark(it) }
    }

    private var ownerChat: Uuid? = null

    @Test
    fun alarmExtrasAreBuiltRight() {
        val intent = alarmIntent(hour = 7, minute = 30, label = "Gym", days = listOf("mon", "Wednesday", "sun"))
        assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action)
        assertEquals(7, intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(30, intent.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))
        assertEquals("Gym", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
        assertEquals(arrayListOf(Calendar.MONDAY, Calendar.WEDNESDAY, Calendar.SUNDAY), intent.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS))

        val once = alarmIntent(hour = 0, minute = 5, label = null, days = null)
        assertFalse("a one-off alarm has no days", once.hasExtra(AlarmClock.EXTRA_DAYS))
        assertFalse(once.hasExtra(AlarmClock.EXTRA_MESSAGE))
    }

    @Test
    fun timerExtrasAreBuiltRight() {
        val intent = timerIntent(seconds = 300, label = "Tea")
        assertEquals(AlarmClock.ACTION_SET_TIMER, intent.action)
        assertEquals(300, intent.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
        assertEquals("Tea", intent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertTrue(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))
    }

    @Test
    fun badArgumentsAreRefusedBeforeAnythingFires() {
        clockApp()
        val alarm = setAlarmTool(app, inApp, open)
        val timer = setTimerTool(app, inApp, open)
        for (bad in listOf("""{"hour":24,"minute":0}""", """{"hour":7,"minute":60}""", """{"minute":5}""", """{"hour":7,"minute":0,"days":["someday"]}""")) {
            assertEquals(bad, "invalid_arguments", call(alarm, bad).str("error"))
        }
        for (bad in listOf("""{"seconds":0}""", """{"seconds":86401}""", """{}""")) {
            assertEquals(bad, "invalid_arguments", call(timer, bad).str("error"))
        }
        assertNull("nothing started", shadowOf(app).nextStartedActivity)
    }

    @Test
    fun alarmAndTimerFireInHisChatWithDispatchedEffect() {
        clockApp()
        val alarm = call(setAlarmTool(app, inApp, open), """{"hour":6,"minute":45,"label":"Wake up","days":["mon","fri"]}""")
        assertNull(alarm.str("error"))
        assertEquals("dispatched", alarm.str("effect"))
        val started = shadowOf(app).nextStartedActivity
        assertEquals(AlarmClock.ACTION_SET_ALARM, started.action)
        assertEquals(6, started.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertTrue(started.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false))

        val timer = call(setTimerTool(app, inApp, open), """{"seconds":600,"label":"Pasta"}""")
        assertEquals("dispatched", timer.str("effect"))
        assertEquals(600, shadowOf(app).nextStartedActivity.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))
    }

    @Test
    fun noClockAppIsSaidPlainly() {
        val result = call(setTimerTool(app, inApp, open), """{"seconds":60}""")
        assertEquals("no_clock_app", result.str("error"))
        assertNull(result.str("effect"))
    }

    @Test
    fun refusedInTurnsHeIsNotPresentFor() {
        // Auto-approved in his chat, so a group, another person's chat or a turn the app wrote must
        // not set an alarm on his phone.
        clockApp()
        fun ctx(id: Uuid, headless: Boolean) = ToolInvocationContext(callerConversationId = id.toString(), isHeadless = headless, isOwnerChannel = headless)
        val appTurn = Uuid.random()
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.beginAppTurn(appTurn)
        try {
            for ((label, invocation) in listOf(
                "a group chat" to ctx(Uuid.random(), true),
                "an app-written turn" to ctx(appTurn, false),
                "no context" to ToolInvocationContext.EMPTY,
            )) {
                assertEquals(label, "not_present", call(setAlarmTool(app, invocation, open), """{"hour":7,"minute":0}""").str("error"))
                assertEquals(label, "not_present", call(setTimerTool(app, invocation, open), """{"seconds":60}""").str("error"))
            }
        } finally {
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.endAppTurn(appTurn)
        }
        assertNull("nothing started", shadowOf(app).nextStartedActivity)

        // His own private Telegram chat sets it.
        val owner = Uuid.random()
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(owner)
        ownerChat = owner
        assertEquals("dispatched", call(setTimerTool(app, ctx(owner, true), open), """{"seconds":60}""").str("effect"))
    }

    @Test
    fun aBackgroundCallerIsToldToOpenAxon() {
        // Fix round 1, I1: from a Telegram turn with Axon in the background Android drops the clock
        // screen silently, so the tool refuses before firing instead of answering "set".
        clockApp()
        val closed = gate(mayOpen = false)
        val alarm = call(setAlarmTool(app, inApp, closed), """{"hour":6,"minute":30}""")
        assertEquals("alarm_needs_app_open", alarm.str("error"))
        assertEquals(
            "I can't set a clock alarm while Axon is in the background. Open Axon and ask again, or I can add a reminder instead.",
            alarm.str("detail"),
        )
        assertEquals("alarm_needs_app_open", call(setTimerTool(app, inApp, closed), """{"seconds":60}""").str("error"))
        assertNull("nothing started", shadowOf(app).nextStartedActivity)
    }

    @Test
    fun theReadbackDecidesWhetherItSaysSet() {
        val at = 1_800_000_000_000L
        assertEquals("the next alarm is the one asked for", ToolEffect.VERIFIED, alarmReadbackEffect(at + 20_000, at))
        assertEquals("an earlier standing alarm", ToolEffect.DISPATCHED, alarmReadbackEffect(at - 3_600_000, at))
        assertEquals("a later alarm", ToolEffect.DISPATCHED, alarmReadbackEffect(at + 3_600_000, at))
        assertEquals("no alarm at all", ToolEffect.DISPATCHED, alarmReadbackEffect(null, at))

        clockApp()
        val verified = call(
            setAlarmTool(app, inApp, gate(next = { nextAlarmAt(java.time.ZonedDateTime.now(), 6, 45, null) })),
            """{"hour":6,"minute":45}""",
        )
        assertEquals("verified", verified.str("effect"))
        assertTrue(verified.toString(), verified.str("result")!!.startsWith("Alarm set for 06:45"))
        val unconfirmed = call(setAlarmTool(app, inApp, gate(next = { null })), """{"hour":6,"minute":45}""")
        assertEquals("dispatched", unconfirmed.str("effect"))
        assertTrue(unconfirmed.toString(), unconfirmed.str("result")!!.startsWith("Asked the clock app"))
        assertFalse("never says set unless read back", unconfirmed.toString().contains("set for"))

        // Fix round 2, O1: his standing earlier alarm says nothing about the new one.
        val standing = nextAlarmAt(java.time.ZonedDateTime.now(), 6, 45, null) - 3_600_000L
        val behindAnother = call(setAlarmTool(app, inApp, gate(next = { standing })), """{"hour":6,"minute":45}""")
        assertEquals("dispatched", behindAnother.str("effect"))
        assertEquals(
            "Asked the clock app. Your next alarm is at 05:45, so I can't confirm this one yet.",
            behindAnother.str("result"),
        )
    }

    @Test
    fun alarmsAskNothingInHisChatAndNeverRunUnattended() {
        for (name in listOf(SET_ALARM_TOOL, SET_TIMER_TOOL)) {
            assertEquals(name, ToolPolicyClass.WRITE_LOCAL, TOOL_POLICY_CLASSES[name])
            assertFalse("$name is auto-approved in his chat", ToolApprovalDefaults.requiresApproval(name))
            assertFalse("$name never runs unattended", ToolApprovalDefaults.allowedUnattended(name))
            assertTrue(name in ToolApprovalDefaults.UNATTENDED_FORBIDDEN)
        }
        assertEquals(setOf(SET_ALARM_TOOL, SET_TIMER_TOOL), TOOL_FAMILIES["alarm clock"])
    }
}

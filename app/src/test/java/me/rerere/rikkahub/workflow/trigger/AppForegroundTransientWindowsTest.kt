package me.rerere.rikkahub.workflow.trigger

import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The accessibility service reports every window that takes focus, including ones that sit over
 * an app without replacing it: the keyboard, the notification shade. Each one counted as leaving
 * the app and coming back, so typing a message in WhatsApp fired "WhatsApp closed" and "WhatsApp
 * launched" again.
 */
class AppForegroundTransientWindowsTest {

    private val scope = CoroutineScope(SupervisorJob())
    private val fired = Collections.synchronizedList(mutableListOf<String>())
    private val family = AppForegroundTriggerFamily(scope)

    private fun workflow(id: String, trigger: TriggerSpec) = WorkflowDefinition(
        id = id,
        name = id,
        trigger = trigger,
        actions = listOf(WorkflowAction(tool = "wait", args = JsonObject(emptyMap()))),
    )

    @Before
    fun setUp() = runBlocking {
        AppForegroundLastKnown.value = null
        family.sync(
            listOf(workflow("launched", TriggerSpec.AppLaunched("com.whatsapp")), workflow("closed", TriggerSpec.AppClosed("com.whatsapp"))),
        ) { id, _ -> fired += id }
    }

    @After
    fun tearDown() = runBlocking {
        family.shutdown()
        scope.cancel()
    }

    private fun sequence(vararg packages: String): List<String> {
        packages.forEach { AppForegroundDispatcher.onForegroundChange(it) }
        Thread.sleep(300) // fires hop onto an IO coroutine
        return fired.sorted()
    }

    @Test
    fun `the notification shade over an app is not leaving it`() {
        assertEquals(listOf("launched"), sequence("com.whatsapp", "com.android.systemui", "com.whatsapp"))
    }

    @Test
    fun `the keyboard over an app is not leaving it, a real switch still is`() {
        AppForegroundDispatcher.setKeyboardPackages(listOf("com.samsung.android.honeyboard"))
        try {
            assertEquals(listOf("launched"), sequence("com.whatsapp", "com.samsung.android.honeyboard", "com.whatsapp"))
            assertEquals(listOf("closed", "launched"), sequence("me.rerere.rikkahub"))
        } finally {
            AppForegroundDispatcher.setKeyboardPackages(emptyList())
        }
    }
}

package me.rerere.rikkahub.workflow.trigger

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.Looper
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * Headset and Wi-Fi state broadcasts are sticky: registering the receiver replays the current
 * state, which fired "plugged in" / "connected" every time a workflow was saved or the app
 * started. Wi-Fi also re-broadcasts "connected" when the phone roams between access points.
 * Both families now fire only when the state actually changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BroadcastTriggerEdgeTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob())
    private val fired = Collections.synchronizedList(mutableListOf<String>())
    private val record = TriggerFireCallback { id, _ -> fired += id }

    @After
    fun tearDown() = scope.cancel()

    private fun workflow(id: String, trigger: TriggerSpec) = WorkflowDefinition(
        id = id,
        name = id,
        trigger = trigger,
        actions = listOf(WorkflowAction(tool = "wait", args = JsonObject(emptyMap()))),
    )

    /** Delivers [intent] and returns what fired, in a stable order. */
    private fun deliver(intent: Intent): List<String> {
        fired.clear()
        context.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(300) // fires hop onto an IO coroutine
        return fired.sorted()
    }

    private fun headset(state: Int) = Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", state)

    @Suppress("DEPRECATION")
    private fun wifi(state: NetworkInfo.State, detailed: NetworkInfo.DetailedState) =
        Intent(WifiManager.NETWORK_STATE_CHANGED_ACTION).putExtra(
            WifiManager.EXTRA_NETWORK_INFO,
            ShadowNetworkInfo.newInstance(detailed, ConnectivityManager.TYPE_WIFI, 0, true, state),
        )

    @Suppress("DEPRECATION")
    @Test
    fun `headphones fire on a change, not on the replayed state or a repeat`() = runBlocking {
        context.sendStickyBroadcast(headset(1))
        val family = HeadphoneTriggerFamily(context, scope)
        fired.clear()
        family.sync(listOf(workflow("in", TriggerSpec.HeadphonesPlugged), workflow("out", TriggerSpec.HeadphonesUnplugged)), record)
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(300)
        assertEquals("registering replays the current state; nothing changed", emptyList<String>(), fired.sorted())

        assertEquals(emptyList<String>(), deliver(headset(1)))
        assertEquals(listOf("out"), deliver(headset(0)))
        assertEquals(listOf("in"), deliver(headset(1)))
        family.shutdown()
    }

    @Suppress("DEPRECATION")
    @Test
    fun `wifi fires on connect and disconnect, not on roaming or the replayed state`() = runBlocking {
        val connected = wifi(NetworkInfo.State.CONNECTED, NetworkInfo.DetailedState.CONNECTED)
        context.sendStickyBroadcast(connected)
        val family = WifiTriggerFamily(context, scope)
        fired.clear()
        family.sync(listOf(workflow("on", TriggerSpec.WifiConnected()), workflow("off", TriggerSpec.WifiDisconnected())), record)
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(300)
        assertEquals("registering replays the current state; nothing changed", emptyList<String>(), fired.sorted())

        assertEquals("roaming to another access point re-broadcasts connected", emptyList<String>(), deliver(connected))
        assertEquals(listOf("off"), deliver(wifi(NetworkInfo.State.DISCONNECTED, NetworkInfo.DetailedState.DISCONNECTED)))
        assertEquals(
            "a connection being set up is not a disconnect",
            emptyList<String>(),
            deliver(wifi(NetworkInfo.State.CONNECTING, NetworkInfo.DetailedState.OBTAINING_IPADDR)),
        )
        assertEquals(listOf("on"), deliver(connected))
        family.shutdown()
    }
}

package me.rerere.rikkahub.workflow.trigger

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Bluetooth workflow trigger. ACL connect/disconnect are sent by the Bluetooth stack's own
 * process, not system_server, and a RECEIVER_NOT_EXPORTED runtime receiver refuses them: "when my
 * car connects" never ran and left no trace. Robolectric delivers to any receiver, so the
 * registration flag is what is checked; the phone check is in the batch report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BluetoothTriggerDeliveryTest {

    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val fired = CopyOnWriteArrayList<String>()
    private val callback = TriggerFireCallback { wfId, _ -> fired += wfId }
    private var now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private val carConnects = WorkflowDefinition(
        id = "wf-car",
        name = "Car navigation",
        trigger = TriggerSpec.BluetoothDeviceConnected(deviceAddress = null),
        actions = emptyList(),
    )

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        context.getSharedPreferences("workflow_trigger_armed", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun registeredFlags(family: BaseBroadcastTriggerFamily): Int =
        shadowOf(context).registeredReceivers.single { wrapper ->
            family.intentFilter.actionsIterator().asSequence().all { wrapper.intentFilter.hasAction(it) }
        }.flags

    @Test
    fun `the Bluetooth receiver is exported and the system-server families are not`() = runBlocking {
        val bluetooth = BluetoothTriggerFamily(context, scope) { now }
        bluetooth.sync(listOf(carConnects), callback)
        assertEquals(Context.RECEIVER_EXPORTED, registeredFlags(bluetooth) and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED))

        val wifi = WifiTriggerFamily(context, scope)
        wifi.sync(
            listOf(WorkflowDefinition(id = "wf-wifi", name = "Home", trigger = TriggerSpec.WifiConnected(ssid = null), actions = emptyList())),
            callback,
        )
        assertEquals(Context.RECEIVER_NOT_EXPORTED, registeredFlags(wifi) and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED))
        bluetooth.shutdown()
        wifi.shutdown()
    }

    @Test
    fun `a connect fires the workflow`() = runBlocking {
        val bluetooth = BluetoothTriggerFamily(context, scope) { now }
        bluetooth.sync(listOf(carConnects), callback)
        context.sendBroadcast(connected())
        shadowOf(Looper.getMainLooper()).idle()
        // The fire is dispatched off the receiver thread.
        val deadline = System.currentTimeMillis() + 2_000
        while (fired.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals(listOf("wf-car"), fired.toList())
        bluetooth.shutdown()
    }

    @Test
    fun `a trigger armed for a week without a fire says so, once`() = runBlocking {
        val nm = context.getSystemService(NotificationManager::class.java)
        BluetoothTriggerFamily(context, scope) { now }.also { it.sync(listOf(carConnects), callback); it.shutdown() }
        now += 6 * day
        BluetoothTriggerFamily(context, scope) { now }.also { it.sync(listOf(carConnects), callback); it.shutdown() }
        assertTrue("not before a week", shadowOf(nm).allNotifications.isEmpty())

        now += 2 * day
        BluetoothTriggerFamily(context, scope) { now }.also { it.sync(listOf(carConnects), callback); it.shutdown() }
        val hint = shadowOf(nm).allNotifications.single()
        assertTrue(hint.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("Car navigation"))

        nm.cancelAll()
        now += 2 * day
        BluetoothTriggerFamily(context, scope) { now }.also { it.sync(listOf(carConnects), callback); it.shutdown() }
        assertTrue("only once", shadowOf(nm).allNotifications.isEmpty())
    }

    @Test
    fun `a trigger that fired is never hinted`() = runBlocking {
        val nm = context.getSystemService(NotificationManager::class.java)
        val first = BluetoothTriggerFamily(context, scope) { now }
        first.sync(listOf(carConnects), callback)
        context.sendBroadcast(connected())
        shadowOf(Looper.getMainLooper()).idle()
        first.shutdown()

        now += 30 * day
        BluetoothTriggerFamily(context, scope) { now }.also { it.sync(listOf(carConnects), callback); it.shutdown() }
        assertTrue(shadowOf(nm).allNotifications.isEmpty())
    }

    @Test
    fun `the screen family still listens for the unlock`() {
        assertTrue(ScreenTriggerFamily(context, scope).intentFilter.hasAction(Intent.ACTION_USER_PRESENT))
    }

    private fun connected(): Intent {
        @Suppress("DEPRECATION")
        val device: BluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55")
        return Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
    }
}

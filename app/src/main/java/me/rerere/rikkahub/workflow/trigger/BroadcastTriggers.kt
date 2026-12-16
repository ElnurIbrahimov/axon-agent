package me.rerere.rikkahub.workflow.trigger

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition

/**
 * Phase 12 — six trigger families that all share the same shape: register a runtime
 * BroadcastReceiver when at least one workflow uses the family, unregister when the last
 * one is disabled. Receivers run on the registered handler thread; we hop to [scope] to
 * dispatch fires so callbacks don't block the receiver dispatcher.
 *
 * Battery and screen are handled in dedicated files because of transition-tracking and
 * runtime-only registration nuances respectively.
 */
internal abstract class BaseBroadcastTriggerFamily(
    protected val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) : WorkflowTriggerFamily {

    @Volatile private var receiver: BroadcastReceiver? = null
    @Volatile private var matchingSnapshot: List<WorkflowDefinition> = emptyList()

    abstract val intentFilter: IntentFilter
    abstract fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>>

    /**
     * Registered exported (API 33+): the family's broadcasts come from a system process other than
     * system_server, which a not-exported runtime receiver refuses. Only protected system
     * broadcasts may use it, so no app can fake one.
     */
    open val exportedReceiver: Boolean = false

    /** Say once when a workflow has waited this long and its trigger never fired; null = never. */
    open val neverFiredHintAfterMs: Long? = null

    private val armedPrefs by lazy { context.getSharedPreferences(ARMED_PREFS, Context.MODE_PRIVATE) }

    /**
     * Notes when each workflow was first armed and, the first time one has waited
     * [neverFiredHintAfterMs] without a single fire, tells him once. A trigger the phone never
     * delivers used to fail with no trace at all.
     */
    private fun checkNeverFired(matching: List<WorkflowDefinition>) {
        val after = neverFiredHintAfterMs ?: return
        try {
            val now = clock()
            val ids = matching.map { it.id }.toSet()
            armedPrefs.edit {
                // Forget workflows this family no longer serves (deleted, disabled, re-triggered).
                armedPrefs.all.keys.filter { key -> key.startsWith("$name:") && key.substringAfter("$name:").substringBefore('|') !in ids }
                    .forEach { remove(it) }
                for (wf in matching) {
                    val armedKey = "$name:${wf.id}|armed"
                    if (armedPrefs.getBoolean("$name:${wf.id}|fired", false) || armedPrefs.getBoolean("$name:${wf.id}|hinted", false)) continue
                    val armedAt = armedPrefs.getLong(armedKey, 0L)
                    if (armedAt == 0L) {
                        putLong(armedKey, now)
                    } else if (now - armedAt >= after) {
                        postNeverFiredHint(wf)
                        putBoolean("$name:${wf.id}|hinted", true)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "$name never-fired check failed", e)
        }
    }

    private fun markFired(workflowIds: List<String>) {
        if (neverFiredHintAfterMs == null) return
        runCatching {
            armedPrefs.edit { workflowIds.forEach { putBoolean("$name:$it|fired", true) } }
        }.onFailure { Log.w(TAG, "$name fire mark failed", it) }
    }

    private fun postNeverFiredHint(wf: WorkflowDefinition) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(WORKFLOW_RUNS_CHANNEL) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(WORKFLOW_RUNS_CHANNEL, "Workflow runs", android.app.NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        me.rerere.rikkahub.utils.NotificationUtil.notify(context, WORKFLOW_RUNS_CHANNEL, NEVER_FIRED_NOTIFICATION_ID, tag = wf.id) {
            title = context.getString(me.rerere.rikkahub.R.string.workflow_trigger_never_fired_title)
            content = context.getString(me.rerere.rikkahub.R.string.workflow_trigger_never_fired_body, wf.name)
            autoCancel = true
        }
    }

    /**
     * A sticky broadcast replays the current state when the receiver registers. That is the
     * starting point to compare later events against, not an event: families that fire on a
     * change remember it here.
     */
    open fun seed(intent: Intent) {}

    /** What the steps read as `{{trigger.*}}` for [spec]; read right after [matchEvent]. */
    open fun payloadFor(intent: Intent, spec: TriggerSpec): JsonObject = JsonObject(emptyMap())

    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) {
        matchingSnapshot = matching
        checkNeverFired(matching)
        if (matching.isEmpty()) {
            unregisterReceiver()
            return
        }
        ensureReceiverRegistered(callback)
    }

    private fun ensureReceiverRegistered(callback: TriggerFireCallback) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val event = intent ?: return
                if (isInitialStickyBroadcast) {
                    runCatching { seed(event) }.onFailure { Log.w(TAG, "$name seed failed", it) }
                    return
                }
                val matches = runCatching { matchEvent(event, matchingSnapshot) }.getOrElse {
                    Log.w(TAG, "$name match failed", it); emptyList()
                }
                if (matches.isEmpty()) return
                markFired(matches.map { it.first })
                val fires = matches.map { (wfId, spec) ->
                    Triple(wfId, spec, runCatching { payloadFor(event, spec) }.getOrElse {
                        Log.w(TAG, "$name payload failed", it); JsonObject(emptyMap())
                    })
                }
                scope.launch(Dispatchers.IO) {
                    for ((wfId, spec, payload) in fires) {
                        runCatching { callback.onFire(wfId, spec, payload) }.onFailure {
                            Log.w(TAG, "$name fire failed for wf=$wfId", it)
                        }
                    }
                }
            }
        }
        try {
            // API 33+ needs an explicit choice. Not exported accepts only system_server and this
            // app, which fits the Wi-Fi, power, headset and screen broadcasts; see [exportedReceiver].
            val flags = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> 0
                exportedReceiver -> Context.RECEIVER_EXPORTED
                else -> Context.RECEIVER_NOT_EXPORTED
            }
            context.registerReceiver(r, intentFilter, flags)
            receiver = r
            Log.d(TAG, "$name: receiver registered (${matchingSnapshot.size} workflow(s))")
        } catch (t: Throwable) {
            Log.w(TAG, "$name: registerReceiver failed", t)
        }
    }

    private fun unregisterReceiver() {
        val r = receiver ?: return
        runCatching { context.unregisterReceiver(r) }
            .onFailure { Log.w(TAG, "$name: unregisterReceiver failed", it) }
        receiver = null
        Log.d(TAG, "$name: receiver unregistered")
    }

    override suspend fun shutdown() = unregisterReceiver()

    companion object {
        private const val TAG = "WorkflowTrigger"
        private const val ARMED_PREFS = "workflow_trigger_armed"
        private const val WORKFLOW_RUNS_CHANNEL = "workflow_runs"
        private const val NEVER_FIRED_NOTIFICATION_ID = 7712
    }
}

// -- WiFi connect / disconnect ---------------------------------------------------------

internal class WifiTriggerFamily(context: Context, scope: CoroutineScope)
    : BaseBroadcastTriggerFamily(context, scope) {

    override val name = "wifi"
    override val intentFilter = IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION)

    override fun handles(spec: TriggerSpec): Boolean =
        spec is TriggerSpec.WifiConnected || spec is TriggerSpec.WifiDisconnected

    /**
     * SSID remembered from the last connect event. By the time the disconnect broadcast
     * arrives the WifiManager no longer reports an SSID, so an ssid-filtered
     * wifi_disconnected trigger can only be matched against this remembered value.
     */
    @Volatile private var lastConnectedSsid: String? = null

    /** The network the last matched event was about: joined, or the one just left. */
    @Volatile private var eventSsid: String? = null

    /** The last state that counted: connected or not. Null until the first broadcast. */
    @Volatile private var connected: Boolean? = null

    /**
     * True when connected, false when disconnected, null while a connection is being set up or
     * torn down: those in-between states are neither, and used to fire "disconnected".
     */
    @Suppress("DEPRECATION") // NetworkInfo is the only state this broadcast carries.
    private fun connectedIn(intent: Intent): Boolean? =
        when (intent.getParcelableExtra<android.net.NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)?.state) {
            android.net.NetworkInfo.State.CONNECTED -> true
            android.net.NetworkInfo.State.DISCONNECTED -> false
            else -> null
        }

    override fun seed(intent: Intent) {
        val now = connectedIn(intent) ?: return
        connected = now
        if (now) currentSsid()?.let { lastConnectedSsid = it }
    }

    override fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>> {
        val isConnected = connectedIn(intent) ?: return emptyList()
        val ssid = if (isConnected) currentSsid() else null
        if (isConnected && ssid != null) lastConnectedSsid = ssid
        // Roaming between access points re-broadcasts "connected": only a change fires.
        if (connected == isConnected) return emptyList()
        connected = isConnected
        eventSsid = if (isConnected) ssid else lastConnectedSsid
        val matches = mutableListOf<Pair<String, TriggerSpec>>()
        for (wf in workflows) {
            val t = wf.trigger
            when {
                isConnected && t is TriggerSpec.WifiConnected ->
                    if (t.ssid.isNullOrBlank() || (ssid != null && ssid.equals(t.ssid, ignoreCase = true))) {
                        matches += wf.id to t
                    }
                !isConnected && t is TriggerSpec.WifiDisconnected ->
                    if (t.ssid.isNullOrBlank()
                        || lastConnectedSsid?.equals(t.ssid, ignoreCase = true) == true
                    ) {
                        matches += wf.id to t
                    }
            }
        }
        // One disconnect per connection: clear the remembered SSID so a spurious repeat
        // of the disconnect broadcast doesn't re-fire ssid-filtered workflows.
        if (!isConnected) lastConnectedSsid = null
        return matches
    }

    override fun payloadFor(intent: Intent, spec: TriggerSpec): JsonObject =
        buildJsonObject { eventSsid?.let { put("ssid", it) } }

    @Suppress("DEPRECATION")
    private fun currentSsid(): String? = try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf {
            it.isNotBlank() && it != "<unknown ssid>"
        }
    } catch (e: Throwable) {
        Log.w("WorkflowTrigger", "wifi: currentSsid lookup failed", e)
        null
    }
}

// -- Bluetooth connect / disconnect ----------------------------------------------------

internal class BluetoothTriggerFamily(
    context: Context,
    scope: CoroutineScope,
    clock: () -> Long = System::currentTimeMillis,
) : BaseBroadcastTriggerFamily(context, scope, clock) {

    override val name = "bluetooth"

    // ACL connect/disconnect come from the Bluetooth stack's own process (uid bluetooth), not
    // system_server: a not-exported receiver refused them, so the trigger never fired. Both are
    // protected broadcasts, so being exported lets no other app fake one.
    override val exportedReceiver = true

    // The phone's Bluetooth delivery is the part a test cannot see: say so if it stays silent.
    override val neverFiredHintAfterMs: Long = 7L * 24 * 60 * 60 * 1000
    override val intentFilter = IntentFilter().apply {
        addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
    }

    override fun handles(spec: TriggerSpec): Boolean =
        spec is TriggerSpec.BluetoothDeviceConnected || spec is TriggerSpec.BluetoothDeviceDisconnected

    override fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>> {
        val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        }
        val mac = try { device?.address } catch (_: SecurityException) { null }
        val isConnect = intent.action == BluetoothDevice.ACTION_ACL_CONNECTED
        val matches = mutableListOf<Pair<String, TriggerSpec>>()
        for (wf in workflows) {
            val t = wf.trigger
            when {
                isConnect && t is TriggerSpec.BluetoothDeviceConnected ->
                    if (t.deviceAddress.isNullOrBlank() || mac.equals(t.deviceAddress, ignoreCase = true)) {
                        matches += wf.id to t
                    }
                !isConnect && t is TriggerSpec.BluetoothDeviceDisconnected ->
                    if (t.deviceAddress.isNullOrBlank() || mac.equals(t.deviceAddress, ignoreCase = true)) {
                        matches += wf.id to t
                    }
            }
        }
        return matches
    }
}

// -- Headphones plug / unplug ----------------------------------------------------------

internal class HeadphoneTriggerFamily(context: Context, scope: CoroutineScope)
    : BaseBroadcastTriggerFamily(context, scope) {

    override val name = "headphones"
    override val intentFilter = IntentFilter(Intent.ACTION_HEADSET_PLUG)

    override fun handles(spec: TriggerSpec): Boolean =
        spec is TriggerSpec.HeadphonesPlugged || spec is TriggerSpec.HeadphonesUnplugged

    /** The last plug state seen. Null until the first broadcast. */
    @Volatile private var lastPlugged: Boolean? = null

    override fun seed(intent: Intent) {
        intent.getIntExtra("state", -1).takeIf { it >= 0 }?.let { lastPlugged = it == 1 }
    }

    override fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>> {
        val state = intent.getIntExtra("state", -1)
        if (state < 0) return emptyList()
        val plugged = state == 1
        if (lastPlugged == plugged) return emptyList()
        lastPlugged = plugged
        val matches = mutableListOf<Pair<String, TriggerSpec>>()
        for (wf in workflows) {
            val t = wf.trigger
            if (plugged && t is TriggerSpec.HeadphonesPlugged) matches += wf.id to t
            if (!plugged && t is TriggerSpec.HeadphonesUnplugged) matches += wf.id to t
        }
        return matches
    }
}

// -- Power connect / disconnect --------------------------------------------------------

internal class PowerTriggerFamily(context: Context, scope: CoroutineScope)
    : BaseBroadcastTriggerFamily(context, scope) {

    override val name = "power"
    override val intentFilter = IntentFilter().apply {
        addAction(Intent.ACTION_POWER_CONNECTED)
        addAction(Intent.ACTION_POWER_DISCONNECTED)
    }

    override fun handles(spec: TriggerSpec): Boolean =
        spec is TriggerSpec.PowerConnected || spec is TriggerSpec.PowerDisconnected

    override fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>> {
        val isConnect = intent.action == Intent.ACTION_POWER_CONNECTED
        val matches = mutableListOf<Pair<String, TriggerSpec>>()
        for (wf in workflows) {
            val t = wf.trigger
            if (isConnect && t is TriggerSpec.PowerConnected) matches += wf.id to t
            if (!isConnect && t is TriggerSpec.PowerDisconnected) matches += wf.id to t
        }
        return matches
    }
}

// -- Screen on / off (runtime-only registration; manifest doesn't deliver these) -------

internal class ScreenTriggerFamily(context: Context, scope: CoroutineScope)
    : BaseBroadcastTriggerFamily(context, scope) {

    override val name = "screen"
    override val intentFilter = IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_USER_PRESENT)
    }

    override fun handles(spec: TriggerSpec): Boolean =
        spec is TriggerSpec.ScreenOn || spec is TriggerSpec.ScreenOff || spec is TriggerSpec.ScreenUnlocked

    override fun matchEvent(intent: Intent, workflows: List<WorkflowDefinition>): List<Pair<String, TriggerSpec>> {
        val matches = mutableListOf<Pair<String, TriggerSpec>>()
        if (intent.action == Intent.ACTION_USER_PRESENT) {
            // Unlock is a distinct moment from screen-on (no PIN after
            // wake still counts as an unlock when the keyguard dismisses).
            for (wf in workflows) {
                val t = wf.trigger
                if (t is TriggerSpec.ScreenUnlocked) matches += wf.id to t
            }
            return matches
        }
        val isOn = intent.action == Intent.ACTION_SCREEN_ON
        for (wf in workflows) {
            val t = wf.trigger
            if (isOn && t is TriggerSpec.ScreenOn) matches += wf.id to t
            if (!isOn && t is TriggerSpec.ScreenOff) matches += wf.id to t
        }
        return matches
    }
}

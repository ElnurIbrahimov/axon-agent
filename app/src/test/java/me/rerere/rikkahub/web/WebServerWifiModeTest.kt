package me.rerere.rikkahub.web

import android.app.Application
import android.net.ConnectivityManager
import android.os.Looper
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.WebServiceStep
import me.rerere.rikkahub.service.webServiceStepFor
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/**
 * Wi-Fi mode of the web server, through the real [WebServerManager] (the chat engine rig supplies
 * its dependencies; the phone's Wi-Fi address is the test's).
 *
 * - A short password: anyone on the same Wi-Fi could guess it, the per-address throttle notwithstanding.
 * - No Wi-Fi for a moment: the server stopped for good until he opened the app again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebServerWifiModeTest {

    private var rig: ChatEngineRig? = null
    @Volatile private var address: String? = "192.168.1.20"

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

    private fun manager(password: String): Pair<ChatEngineRig, WebServerManager> {
        val rig = ChatEngineRig().also { rig = it }
        rig.drive { rig.settings.update { it.copy(webServerAccessPassword = password) } }
        val manager = WebServerManager(
            context = rig.app,
            appScope = rig.scope,
            chatService = rig.service,
            conversationRepo = rig.repo,
            folderRepo = rig.koin.get(),
            settingsStore = rig.settings,
            filesManager = rig.koin.get(),
            webSessions = rig.koin.get(),
            roomTaskStore = rig.koin.get(),
            wifiAddress = { address },
        )
        return rig to manager
    }

    private fun ChatEngineRig.awaitAttempt(manager: WebServerManager, after: Long): WebServerState =
        awaitValue(what = { "no start attempt finished: ${manager.state.value}" }) {
            manager.state.value.takeIf { it.startId > after && !it.isLoading && (it.error != null || it.isRunning) }
        }

    private fun callbacks(rig: ChatEngineRig): Set<ConnectivityManager.NetworkCallback> =
        shadowOf(rig.app.getSystemService(ConnectivityManager::class.java)).networkCallbacks

    @Test
    fun `Wi-Fi mode does not start with a short password`() {
        val (rig, manager) = manager(password = "1234")
        manager.start(port = freePort(), localhostOnly = false)
        val state = rig.awaitAttempt(manager, after = 0)
        assertFalse(state.isRunning)
        assertEquals(rig.app.getString(R.string.web_password_too_short), state.error)
    }

    @Test
    fun `the password rule is for Wi-Fi mode only`() {
        assertTrue(wifiModePasswordTooShort(localhostOnly = false, password = "eleven-char"))
        assertFalse(wifiModePasswordTooShort(localhostOnly = false, password = "twelve-chars"))
        assertFalse("localhost mode is unaffected", wifiModePasswordTooShort(localhostOnly = true, password = "1234"))
    }

    @Test
    fun `without Wi-Fi the server waits and starts when Wi-Fi comes back`() {
        address = null
        val (rig, manager) = manager(password = "a-test-pass-1234")
        val port = freePort()
        manager.start(port = port, localhostOnly = false)
        val waiting = rig.awaitAttempt(manager, after = 0)
        assertTrue("it waits instead of failing", waiting.waitingForWifi)
        assertEquals("the network is watched while the server is on", 1, callbacks(rig).size)
        assertEquals(WebServiceStep.SHOW_WAITING_FOR_WIFI, webServiceStepFor(waiting, wasRunning = true, baselineStartId = 0))

        // Wi-Fi is back.
        address = "192.168.1.20"
        callbacks(rig).single().onAvailable(ShadowNetwork.newInstance(1))
        shadowOf(Looper.getMainLooper()).idle()
        // A new start attempt, on the new address (how far it gets depends on this JVM's sockets
        // and key store, which are not what is tested here).
        rig.awaitValue(what = { "Wi-Fi coming back started nothing: ${manager.state.value}" }) {
            manager.state.value.takeIf { it.startId > waiting.startId }
        }
        val settled = rig.awaitValue(what = { "the attempt never ended: ${manager.state.value}" }) {
            manager.state.value.takeIf { !it.isLoading && it.startId > waiting.startId }
        }
        assertFalse("not waiting any more", settled.waitingForWifi)
        assertNotEquals(rig.app.getString(R.string.web_server_no_wifi), settled.error)
        manager.stop()
    }

    @Test
    fun `turning the server off ends the watch`() {
        address = null
        val (rig, manager) = manager(password = "a-test-pass-1234")
        manager.start(port = freePort(), localhostOnly = false)
        rig.awaitAttempt(manager, after = 0)
        assertEquals(1, callbacks(rig).size)
        manager.stop()
        rig.awaitValue(what = { "the watch is still on" }) { callbacks(rig).isEmpty().takeIf { it } }
        assertFalse(manager.state.value.waitingForWifi)
    }

    @Test
    fun `a failed start still stops the service, waiting for Wi-Fi does not`() {
        val failed = WebServerState(error = "Port 8080 is already in use", startId = 2)
        assertEquals(WebServiceStep.STOP, webServiceStepFor(failed, wasRunning = false, baselineStartId = 1))
        val waiting = failed.copy(error = "no wifi", waitingForWifi = true)
        assertEquals(WebServiceStep.SHOW_WAITING_FOR_WIFI, webServiceStepFor(waiting, wasRunning = true, baselineStartId = 1))
    }

    @Test
    fun `guesses spread over many addresses run into one budget, and the phone is told once`() {
        var notices = 0
        val throttle = LoginThrottle(onManyFailures = { notices++ })
        val t0 = 1_700_000_000_000L
        repeat(30) { i ->
            assertNull("address $i gets its free try", throttle.acquire("10.0.0.$i", t0))
            throttle.recordRejected(t0)
        }
        assertNotNull("a fresh address must wait too", throttle.acquire("10.0.1.1", t0))
        assertEquals("one notice", 1, notices)
        // An hour on, the window has moved and tries open again.
        assertNull(throttle.acquire("10.0.1.1", t0 + 60 * 60_000L))
    }

    @Test
    fun `a used-up password budget does not block pairing, and pairing does not use it up`() {
        val throttle = LoginThrottle()
        val t0 = 1_700_000_000_000L
        repeat(30) { i -> assertNull(throttle.acquire("10.0.0.$i", t0)); throttle.recordRejected(t0) }
        assertNotNull("password sign-ins wait", throttle.acquire("10.0.5.5", t0))
        // His browser exchanges a pairing code (single-use, short-lived): still let through.
        assertNull(throttle.acquire("10.0.5.5", t0, countGlobally = false))
        throttle.recordSuccess("10.0.5.5", countedGlobally = false)
        assertNotNull("and the password budget is as it was", throttle.acquire("10.0.6.6", t0))

        val fresh = LoginThrottle()
        repeat(40) { i -> assertNull(fresh.acquire("10.1.0.$i", t0, countGlobally = false)) }
        assertNull("wrong codes never fill the password budget", fresh.acquire("10.1.1.1", t0))
    }

    @Test
    fun `his own successful sign-ins do not use up the budget`() {
        val throttle = LoginThrottle()
        val t0 = 1_700_000_000_000L
        repeat(100) { i ->
            assertNull(throttle.acquire("10.0.0.${i % 5}", t0))
            throttle.recordSuccess("10.0.0.${i % 5}")
        }
        assertNull(throttle.acquire("10.0.0.9", t0))
    }
}
